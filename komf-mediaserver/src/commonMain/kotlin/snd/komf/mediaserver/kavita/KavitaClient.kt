package snd.komf.mediaserver.kavita

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import snd.komf.ktor.rateLimiter
import snd.komf.mediaserver.kavita.model.KavitaChapter
import snd.komf.mediaserver.kavita.model.KavitaChapterId
import snd.komf.mediaserver.kavita.model.KavitaLibrary
import snd.komf.mediaserver.kavita.model.KavitaLibraryId
import snd.komf.mediaserver.kavita.model.KavitaSeries
import snd.komf.mediaserver.kavita.model.KavitaSeriesDetails
import snd.komf.mediaserver.kavita.model.KavitaSeriesId
import snd.komf.mediaserver.kavita.model.KavitaSeriesMetadata
import snd.komf.mediaserver.kavita.model.KavitaVolume
import snd.komf.mediaserver.kavita.model.KavitaVolumeId
import snd.komf.mediaserver.kavita.model.request.KavitaChapterMetadataUpdateRequest
import snd.komf.mediaserver.kavita.model.request.KavitaCoverUploadRequest
import snd.komf.mediaserver.kavita.model.request.KavitaSeriesMetadataUpdateRequest
import snd.komf.mediaserver.kavita.model.request.KavitaSeriesUpdateRequest
import snd.komf.model.Image
import java.util.*
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class KavitaClient(
    private val ktor: HttpClient,
    private val json: Json,
    private val apiKey: String,
) {
    private val updatesRateLimiter = rateLimiter(eventsPerInterval = 120, interval = 60.seconds)

    // Kavita saves a chapter's genres, tags and each role of people separately, and
    // each of those saves can wait up to 60 seconds for its database. Its log showed
    // single chapter saves taking over 90 seconds while it was busy, so give writes
    // long enough to get Kavita's own answer.
    private val writeTimeout = 5.minutes

    suspend fun getSeries(seriesId: KavitaSeriesId): KavitaSeries {
        return ktor.get("api/series/${seriesId.value}").body()
    }

    suspend fun getSeries(libraryId: KavitaLibraryId, page: Int): KavitaPage<KavitaSeries> {
        val response = ktor.post("api/series/v2") {
            parameter("pageNumber", page)
            parameter("pageSize", "500")
            contentType(ContentType.Application.Json)
            setBody(
                buildJsonObject {
                    putJsonArray("statements") {
                        add(
                            buildJsonObject {
                                put("field", 19)
                                put("value", libraryId.value.toString())
                                put("comparison", 0)
                            }
                        )
                    }

                }
            )
        }

        val pagination = response.headers["Pagination"]?.let { json.decodeFromString<KavitaPagination>(it) }
        return KavitaPage(
            content = response.body(),
            currentPage = pagination?.currentPage ?: page,
            itemsPerPage = pagination?.itemsPerPage,
            totalItems = pagination?.totalItems,
            totalPages = pagination?.totalPages
        )
    }

    suspend fun getSeriesCover(seriesId: KavitaSeriesId): Image {
        val response: HttpResponse = ktor.get("api/image/series-cover") {
            parameter("seriesId", seriesId.value)
            parameter("apiKey", apiKey)
        }
        val contentType = response.contentType()
        return Image(response.body<ByteArray>(), contentType?.toString())
    }

    suspend fun updateSeries(seriesUpdate: KavitaSeriesUpdateRequest) {
        updatesRateLimiter.acquire()
        ktor.post("api/series/update") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(seriesUpdate)
        }
    }

    // Kavita saves the metadata, then cleans unused people, genres, tags and
    // reading progress out of the whole database before it answers, which can
    // take many minutes on a large library. The adapter does not wait for that
    // answer once the metadata is saved, but it sends saves one at a time, so the
    // timeout is long enough to let each cleanup finish before the next save.
    suspend fun updateSeriesMetadata(metadata: KavitaSeriesMetadataUpdateRequest) {
        updatesRateLimiter.acquire()
        ktor.post("api/series/metadata") {
            timeout { socketTimeoutMillis = 30.minutes.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(metadata)
        }
    }

    suspend fun updateChapterMetadata(metadata: KavitaChapterMetadataUpdateRequest) {
        updatesRateLimiter.acquire()
        ktor.post("api/chapter/update") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(metadata)
        }
    }


    suspend fun getSeriesMetadata(seriesId: KavitaSeriesId): KavitaSeriesMetadata {
        return ktor.get("api/series/metadata") {
            parameter("seriesId", seriesId.value)
        }.body()
    }

    suspend fun getSeriesDetails(seriesId: KavitaSeriesId): KavitaSeriesDetails {
        return ktor.get("api/series/series-detail") {
            parameter("seriesId", seriesId.value)
        }.body()
    }

    suspend fun getVolumes(seriesId: KavitaSeriesId): Collection<KavitaVolume> {
        return ktor.get("api/series/volumes") {
            parameter("seriesId", seriesId.value)
        }.body()
    }

    suspend fun getVolume(volumeId: KavitaVolumeId): KavitaVolume {
        val response = ktor.get("api/series/volume") {
            parameter("volumeId", volumeId.value)
        }
        if (response.status == HttpStatusCode.NoContent || response.status == HttpStatusCode.NotFound)
            throw KavitaResourceNotFoundException()

        return response.body()
    }

    suspend fun getChapter(chapterId: KavitaChapterId): KavitaChapter {
        val response = ktor.get("api/series/chapter") {
            parameter("chapterId", chapterId.value)
        }
        if (response.status == HttpStatusCode.NoContent || response.status == HttpStatusCode.NotFound)
            throw KavitaResourceNotFoundException()

        return response.body()
    }

    suspend fun getChapterCover(chapterId: KavitaChapterId): Image {
        val response = ktor.get("api/image/chapter-cover") {
            parameter("chapterId", chapterId.value)
            parameter("apiKey", apiKey)
        }

        val contentType = response.contentType()
        return Image(response.body(), contentType.toString())
    }

    suspend fun getVolumeCover(volumeId: KavitaVolumeId): Image {
        val response = ktor.get("api/image/volume-cover") {
            parameter("volumeId", volumeId.value)
            parameter("apiKey", apiKey)
        }

        val contentType = response.contentType()
        return Image(response.body(), contentType.toString())
    }

    suspend fun uploadSeriesCover(seriesId: KavitaSeriesId, cover: Image, lockCover: Boolean) {
        updatesRateLimiter.acquire()
        val base64Image = Base64.getEncoder().encodeToString(cover.bytes)
        ktor.post("api/upload/series") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(KavitaCoverUploadRequest(id = seriesId.value, url = base64Image, lockCover))
        }
    }

    suspend fun uploadVolumeCover(volumeId: KavitaVolumeId, cover: Image, lockCover: Boolean) {
        updatesRateLimiter.acquire()
        val base64Image = Base64.getEncoder().encodeToString(cover.bytes)
        ktor.post("api/upload/volume") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(KavitaCoverUploadRequest(id = volumeId.value, url = base64Image, lockCover))
        }
    }

    suspend fun uploadChapterCover(chapterId: KavitaChapterId, cover: Image, lockCover: Boolean) {
        updatesRateLimiter.acquire()
        val base64Image = Base64.getEncoder().encodeToString(cover.bytes)
        ktor.post("api/upload/chapter") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(KavitaCoverUploadRequest(id = chapterId.value, url = base64Image, lockCover))
        }
    }

    suspend fun getLibraries(): Collection<KavitaLibrary> {
        return ktor.get("api/library/libraries").body()
    }

    suspend fun scanSeries(libraryId: KavitaLibraryId, seriesId: KavitaSeriesId) {
        ktor.post("api/series/scan") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("libraryId", libraryId.value)
                put("seriesId", seriesId.value)
            })
        }
    }

    suspend fun scanLibrary(libraryId: KavitaLibraryId) {
        ktor.post("api/library/scan") {
            parameter("libraryId", libraryId.value)
        }
    }

    // Queues one background job in Kavita that rebuilds every unlocked cover of the series from its files.
    suspend fun refreshSeriesCovers(libraryId: KavitaLibraryId, seriesId: KavitaSeriesId) {
        ktor.post("api/series/refresh-metadata") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("libraryId", libraryId.value)
                put("seriesId", seriesId.value)
                put("forceUpdate", true)
                put("forceColorscape", false)
            })
        }
    }

    suspend fun resetChapterLock(chapterId: KavitaChapterId) {
        ktor.post("api/upload/chapter") {
            timeout { socketTimeoutMillis = writeTimeout.inWholeMilliseconds }
            contentType(ContentType.Application.Json)
            setBody(KavitaCoverUploadRequest(id = chapterId.value, url = "", lockCover = false))
        }
    }

}

data class KavitaPage<T>(
    val content: Collection<T>,
    val currentPage: Int,
    val itemsPerPage: Int?,
    val totalItems: Int?,
    val totalPages: Int?,
)

@Serializable
data class KavitaPagination(
    val currentPage: Int,
    val itemsPerPage: Int,
    val totalItems: Int,
    val totalPages: Int,
)