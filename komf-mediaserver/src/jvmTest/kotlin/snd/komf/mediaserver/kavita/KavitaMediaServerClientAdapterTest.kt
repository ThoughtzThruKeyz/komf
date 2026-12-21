package snd.komf.mediaserver.kavita

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import snd.komf.mediaserver.kavita.model.KavitaAgeRating
import snd.komf.mediaserver.kavita.model.KavitaAuthor
import snd.komf.mediaserver.kavita.model.KavitaChapter
import snd.komf.mediaserver.kavita.model.KavitaChapterId
import snd.komf.mediaserver.kavita.model.KavitaSeriesId
import snd.komf.mediaserver.kavita.model.KavitaVolume
import snd.komf.mediaserver.kavita.model.KavitaVolumeId
import snd.komf.mediaserver.model.MediaServerAuthor
import snd.komf.mediaserver.model.MediaServerBookId
import snd.komf.mediaserver.model.MediaServerBookMetadataUpdate
import snd.komf.model.Image
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

class KavitaMediaServerClientAdapterTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val bookId = MediaServerBookId("7")
    private val looseLeaf = volume(id = 3, minNumber = -100_000f)
    private val regularVolume = volume(id = 4, minNumber = 1f)

    private class FakeKavita(
        val chapter: KavitaChapter,
        val volume: KavitaVolume,
        val failingChapterSaves: Int = 0,
    ) {
        val requests = mutableListOf<Pair<String, String>>()
        private var chapterSaves = 0

        fun paths() = requests.map { it.first }
        fun bodiesOf(path: String) = requests.filter { it.first == path }.map { it.second }

        fun MockRequestHandleScope.handle(request: HttpRequestData, json: Json) = run {
            val path = request.url.encodedPath.removePrefix("/")
            val body = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()
            requests += "${request.method.value} $path" to body
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when (path) {
                "api/series/chapter" -> respond(json.encodeToString(chapter), headers = jsonHeaders)
                "api/series/volume" -> respond(json.encodeToString(volume), headers = jsonHeaders)
                "api/image/chapter-cover", "api/image/volume-cover" ->
                    respond(byteArrayOf(1, 2, 3), headers = headersOf(HttpHeaders.ContentType, "image/png"))

                "api/chapter/update" ->
                    if (chapterSaves++ < failingChapterSaves) respond("database is locked", HttpStatusCode.InternalServerError)
                    else respond("")

                else -> respond("")
            }
        }
    }

    private fun adapter(kavita: FakeKavita): KavitaMediaServerClientAdapter {
        val ktor = HttpClient(MockEngine { request -> with(kavita) { handle(request, json) } }) {
            expectSuccess = true
            defaultRequest { url("http://kavita/") }
            install(ContentNegotiation) { json(json) }
            install(HttpTimeout)
        }
        return KavitaMediaServerClientAdapter(
            KavitaClient(ktor, json, apiKey = "key"),
            writeRetryDelays = listOf(Duration.ZERO, Duration.ZERO),
        )
    }

    @Test
    fun `does not save a chapter that already has the metadata`() = runBlocking {
        val kavita = FakeKavita(chapter(writers = listOf("Kim Dong-Hyun")), looseLeaf)
        val update = MediaServerBookMetadataUpdate(
            title = "Chapter 1",
            authors = listOf(MediaServerAuthor(name = "kim dong hyun", role = "WRITER")),
        )

        adapter(kavita).updateBookMetadata(bookId, update)

        assertTrue("POST api/chapter/update" !in kavita.paths(), kavita.paths().toString())
    }

    @Test
    fun `saves a chapter whose metadata changed`() = runBlocking {
        val kavita = FakeKavita(chapter(), looseLeaf)

        adapter(kavita).updateBookMetadata(bookId, MediaServerBookMetadataUpdate(title = "New title"))

        assertEquals(1, kavita.bodiesOf("POST api/chapter/update").size)
    }

    @Test
    fun `tries a failed chapter save again`() = runBlocking {
        val kavita = FakeKavita(chapter(), looseLeaf, failingChapterSaves = 2)

        adapter(kavita).updateBookMetadata(bookId, MediaServerBookMetadataUpdate(title = "New title"))

        assertEquals(3, kavita.bodiesOf("POST api/chapter/update").size)
    }

    @Test
    fun `cover upload reuses the chapter read for the metadata save`() = runBlocking {
        val kavita = FakeKavita(chapter(), looseLeaf)
        val adapter = adapter(kavita)

        adapter.updateBookMetadata(bookId, MediaServerBookMetadataUpdate(title = "New title"))
        adapter.uploadBookThumbnail(bookId, Image(byteArrayOf(9), "image/png"), selected = true, lock = true)

        assertEquals(1, kavita.paths().count { it == "GET api/series/chapter" })
        assertEquals(1, kavita.bodiesOf("POST api/upload/chapter").size)
    }

    @Test
    fun `reset unlocks a locked chapter cover without clearing it`() = runBlocking {
        val kavita = FakeKavita(chapter(coverImageLocked = true), looseLeaf)

        adapter(kavita).resetBookMetadata(bookId, "Chapter 1", 1)

        val upload = json.parseToJsonElement(kavita.bodiesOf("POST api/upload/chapter").single()).jsonObject
        assertTrue(upload["url"]!!.jsonPrimitive.content.isNotEmpty())
        assertEquals(false, upload["lockCover"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `reset leaves an unlocked loose chapter for the series cover rebuild`() = runBlocking {
        val kavita = FakeKavita(chapter(coverImageLocked = false), looseLeaf)

        adapter(kavita).resetBookMetadata(bookId, "Chapter 1", 1)

        assertTrue(kavita.paths().none { it.startsWith("POST") }, kavita.paths().toString())
    }

    @Test
    fun `reset unlocks each volume cover once`() = runBlocking {
        val kavita = FakeKavita(chapter(coverImageLocked = false, volumeId = regularVolume.id), regularVolume)
        val adapter = adapter(kavita)

        adapter.resetBookMetadata(bookId, "Chapter 1", 1)
        adapter.resetBookMetadata(MediaServerBookId("8"), "Chapter 2", 2)

        val upload = json.parseToJsonElement(kavita.bodiesOf("POST api/upload/volume").single()).jsonObject
        assertEquals(false, upload["lockCover"]!!.jsonPrimitive.boolean)
    }

    private fun volume(id: Int, minNumber: Float) = KavitaVolume(
        id = KavitaVolumeId(id),
        minNumber = minNumber,
        maxNumber = minNumber,
        name = "",
        pages = 1,
        seriesId = KavitaSeriesId(1),
        chapters = emptyList(),
    )

    private fun chapter(
        writers: List<String> = emptyList(),
        coverImageLocked: Boolean = false,
        volumeId: KavitaVolumeId = looseLeaf.id,
    ): KavitaChapter {
        val date = LocalDateTime(2020, 1, 1, 0, 0)
        return KavitaChapter(
            id = KavitaChapterId(7),
            pages = 1,
            isSpecial = false,
            title = "1",
            files = emptyList(),
            pagesRead = 0,
            coverImageLocked = coverImageLocked,
            volumeId = volumeId,
            createdUtc = date,
            count = 0,
            totalCount = 0,
            summary = "",
            genres = emptyList(),
            tags = emptyList(),
            ageRating = KavitaAgeRating.UNKNOWN,
            webLinks = "",
            isbn = "",
            releaseDate = date,
            titleName = "Chapter 1",
            sortOrder = 1.0,
            writers = writers.map { KavitaAuthor(id = 1, name = it) },
            coverArtists = emptyList(),
            publishers = emptyList(),
            characters = emptyList(),
            pencillers = emptyList(),
            inkers = emptyList(),
            imprints = emptyList(),
            colorists = emptyList(),
            letterers = emptyList(),
            editors = emptyList(),
            translators = emptyList(),
            teams = emptyList(),
            locations = emptyList(),
            ageRatingLocked = false,
            genresLocked = false,
            tagsLocked = false,
            writerLocked = false,
            characterLocked = false,
            coloristLocked = false,
            editorLocked = false,
            inkerLocked = false,
            imprintLocked = false,
            lettererLocked = false,
            pencillerLocked = false,
            publisherLocked = false,
            translatorLocked = false,
            teamLocked = false,
            locationLocked = false,
            coverArtistLocked = false,
            languageLocked = false,
            summaryLocked = false,
        )
    }
}
