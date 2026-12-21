package snd.komf.mediaserver.kavita

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ServerResponseException
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.LocalTime
import kotlinx.datetime.atTime
import snd.komf.mediaserver.MediaServerClient
import snd.komf.mediaserver.kavita.model.KavitaAgeRating
import snd.komf.mediaserver.kavita.model.KavitaAgeRating.UNKNOWN
import snd.komf.mediaserver.kavita.model.KavitaAuthor
import snd.komf.mediaserver.kavita.model.KavitaChapter
import snd.komf.mediaserver.kavita.model.KavitaChapterId
import snd.komf.mediaserver.kavita.model.KavitaGenre
import snd.komf.mediaserver.kavita.model.KavitaLibrary
import snd.komf.mediaserver.kavita.model.KavitaPublicationStatus
import snd.komf.mediaserver.kavita.model.KavitaSeries
import snd.komf.mediaserver.kavita.model.KavitaSeriesId
import snd.komf.mediaserver.kavita.model.KavitaSeriesMetadata
import snd.komf.mediaserver.kavita.model.KavitaTag
import snd.komf.mediaserver.kavita.model.KavitaVolume
import snd.komf.mediaserver.kavita.model.KavitaVolumeId
import snd.komf.mediaserver.kavita.model.request.KavitaChapterMetadataUpdateRequest
import snd.komf.mediaserver.kavita.model.request.KavitaSeriesMetadataUpdateRequest
import snd.komf.mediaserver.kavita.model.request.KavitaSeriesUpdateRequest
import snd.komf.mediaserver.kavita.model.toKavitaChapterId
import snd.komf.mediaserver.kavita.model.toKavitaLibraryId
import snd.komf.mediaserver.kavita.model.toKavitaSeriesId
import snd.komf.mediaserver.model.MediaServerAlternativeTitle
import snd.komf.mediaserver.model.MediaServerAuthor
import snd.komf.mediaserver.model.MediaServerBook
import snd.komf.mediaserver.model.MediaServerBookId
import snd.komf.mediaserver.model.MediaServerBookMetadata
import snd.komf.mediaserver.model.MediaServerBookMetadataUpdate
import snd.komf.mediaserver.model.MediaServerBookThumbnail
import snd.komf.mediaserver.model.MediaServerLibrary
import snd.komf.mediaserver.model.MediaServerLibraryId
import snd.komf.mediaserver.model.MediaServerSeries
import snd.komf.mediaserver.model.MediaServerSeriesId
import snd.komf.mediaserver.model.MediaServerSeriesMetadata
import snd.komf.mediaserver.model.MediaServerSeriesMetadataUpdate
import snd.komf.mediaserver.model.MediaServerSeriesThumbnail
import snd.komf.mediaserver.model.MediaServerThumbnailId
import snd.komf.mediaserver.model.Page
import snd.komf.model.AuthorRole
import snd.komf.model.Image
import snd.komf.model.SeriesStatus
import snd.komf.model.WebLink
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.io.path.nameWithoutExtension

private val logger = KotlinLogging.logger {}

class KavitaMediaServerClientAdapter(
    private val kavitaClient: KavitaClient,
    // Waits before sending a failed chapter write again
    private val writeRetryDelays: List<Duration> = listOf(15.seconds, 45.seconds),
) : MediaServerClient {
    private val backgroundSaves = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seriesSaveLock = Mutex()
    private val commitPollInterval = 5.seconds

    // updateBookMetadata reads the chapter right before uploadBookThumbnail needs it, and chapters of one volume come
    // one after another, so keep the last chapter and volume read for a short while instead of asking Kavita again
    private val lookupCacheTime = 2.minutes
    @Volatile
    private var recentChapter: Cached<KavitaChapter>? = null
    @Volatile
    private var recentVolume: Cached<KavitaVolume>? = null

    // Volume whose cover lock the current reset already cleared
    @Volatile
    private var unlockedVolume: KavitaVolumeId? = null

    private class Cached<T>(val value: T) {
        private val readAt = TimeSource.Monotonic.markNow()
        fun isFresh(maxAge: Duration) = readAt.elapsedNow() < maxAge
    }

    private suspend fun getChapter(chapterId: KavitaChapterId, reuseRecent: Boolean): KavitaChapter {
        val cached = recentChapter
        if (reuseRecent && cached != null && cached.value.id == chapterId && cached.isFresh(lookupCacheTime))
            return cached.value
        return kavitaClient.getChapter(chapterId).also { recentChapter = Cached(it) }
    }

    private suspend fun getVolume(volumeId: KavitaVolumeId): KavitaVolume {
        val cached = recentVolume
        if (cached != null && cached.value.id == volumeId && cached.isFresh(lookupCacheTime))
            return cached.value
        return kavitaClient.getVolume(volumeId).also { recentVolume = Cached(it) }
    }

    // Kavita can take minutes to save a chapter when its database is busy, and sometimes fails the save with a database
    // error. Sending the same chapter values or cover again gives the same result, so try a couple more times before
    // failing the whole job
    private suspend fun <T> retryWrite(what: String, write: suspend () -> T): T {
        for (retryDelay in writeRetryDelays) {
            try {
                return write()
            } catch (e: Exception) {
                val retryable = e is ServerResponseException ||
                        e is SocketTimeoutException ||
                        e is HttpRequestTimeoutException
                if (!retryable) throw e
                logger.warn { "Kavita did not finish $what (${e.message}); trying again in $retryDelay" }
                delay(retryDelay)
            }
        }
        return write()
    }

    override suspend fun getSeries(seriesId: MediaServerSeriesId): MediaServerSeries {
        val kavitaSeriesId = seriesId.toKavitaSeriesId()
        val series = kavitaClient.getSeries(kavitaSeriesId)
        val metadata = kavitaClient.getSeriesMetadata(kavitaSeriesId)
        val details = kavitaClient.getSeriesDetails(kavitaSeriesId)
        return series.toMediaServerSeries(metadata, details.totalCount)
    }

    override suspend fun getSeries(libraryId: MediaServerLibraryId, pageNumber: Int): Page<MediaServerSeries> {
        val kavitaLibraryId = libraryId.toKavitaLibraryId()
        val kavitaPage = kavitaClient.getSeries(kavitaLibraryId, pageNumber)
        return Page(
            content = kavitaPage.content.map {
                val metadata = kavitaClient.getSeriesMetadata(it.id)
                val details = kavitaClient.getSeriesDetails(it.id)
                it.toMediaServerSeries(metadata, details.totalCount)
            },
            pageNumber = kavitaPage.currentPage,
            totalElements = kavitaPage.totalItems,
            totalPages = kavitaPage.totalPages
        )
    }

    override suspend fun getSeriesThumbnail(seriesId: MediaServerSeriesId): Image? {
        return runCatching { kavitaClient.getSeriesCover(seriesId.toKavitaSeriesId()) }.getOrNull()
    }

    override suspend fun getSeriesThumbnails(seriesId: MediaServerSeriesId): Collection<MediaServerSeriesThumbnail> {
        return emptyList()
    }

    override suspend fun getBook(bookId: MediaServerBookId): MediaServerBook {
        val chapterId = bookId.toKavitaChapterId()
        val chapter = kavitaClient.getChapter(chapterId)
        val volume = kavitaClient.getVolume(chapter.volumeId)

        return chapter.toMediaServerBook(volume)
    }

    override suspend fun getBooks(seriesId: MediaServerSeriesId): Collection<MediaServerBook> {
        return kavitaClient.getVolumes(seriesId.toKavitaSeriesId())
            .flatMap { volume -> volume.chapters.map { it.toMediaServerBook(volume) } }
    }

    override suspend fun getBookThumbnails(bookId: MediaServerBookId): Collection<MediaServerBookThumbnail> {
        return emptyList()
    }

    override suspend fun getBookThumbnail(bookId: MediaServerBookId): Image? {
        return runCatching { kavitaClient.getChapterCover(bookId.toKavitaChapterId()) }.getOrNull()
    }

    override suspend fun getLibrary(libraryId: MediaServerLibraryId): MediaServerLibrary {
        return kavitaClient.getLibraries().first { it.id == libraryId.toKavitaLibraryId() }
            .toMediaServerLibrary()
    }

    override suspend fun getLibraries(): List<MediaServerLibrary> {
        return kavitaClient.getLibraries().map { it.toMediaServerLibrary() }
    }

    override suspend fun updateSeriesMetadata(
        seriesId: MediaServerSeriesId,
        metadata: MediaServerSeriesMetadataUpdate
    ) {
        awaitPendingSeriesSave()
        val newName = metadata.title?.name?.takeIf { it.isNotBlank() }
        val localizedName = metadata.alternativeTitles?.find { it.language != null }
        if (newName != null || metadata.titleSort != null || localizedName != null) {
            val series = kavitaClient.getSeries(seriesId.toKavitaSeriesId())
            updateSeriesTitles(
                series,
                series.toKavitaTitleUpdate(
                    newName,
                    metadata.titleSort?.name,
                    localizedName?.name
                )
            )
        }

        val oldMetadata = kavitaClient.getSeriesMetadata(seriesId.toKavitaSeriesId())
        saveSeriesMetadata(oldMetadata, metadata.toKavitaSeriesMetadataUpdate(oldMetadata))
    }

    // Kavita commits series metadata, then cleans unused people, genres, tags,
    // collections, reading lists and abandoned reading progress out of the whole
    // database before it answers. That can take minutes on a large library, and
    // the cleanup has nothing left to do with this series. So the request runs in
    // the background and the caller returns as soon as Kavita reports the new
    // metadata, or as soon as the request itself finishes, whichever comes first.
    // A request Kavita rejects outright still fails the caller.
    //
    // Saves are sent one at a time, so a library-wide update still waits for each
    // cleanup to finish instead of running many of them at once on Kavita.
    // While Kavita cleans up after a series save, its database lock keeps other
    // writes waiting, and Kavita gives up on them after 30 seconds. So before
    // writing anything, wait for komf's own previous series save, cleanup
    // included, to finish instead of running into it.
    private suspend fun awaitPendingSeriesSave() {
        if (!seriesSaveLock.isLocked) return
        logger.info { "Waiting for Kavita to finish cleaning up after the previous series save" }
        seriesSaveLock.withLock { }
    }

    private suspend fun saveSeriesMetadata(
        before: KavitaSeriesMetadata,
        request: KavitaSeriesMetadataUpdateRequest,
    ) {
        val seriesId = before.seriesId
        val callerMovedOn = AtomicBoolean(false)
        val save = backgroundSaves.async {
            seriesSaveLock.withLock { kavitaClient.updateSeriesMetadata(request) }
        }
        save.invokeOnCompletion { error ->
            if (error != null && callerMovedOn.get())
                logger.warn(error) { "Kavita series ${seriesId.value} metadata request failed after the metadata was saved" }
        }

        while (true) {
            val finished = withTimeoutOrNull(commitPollInterval) { save.await() }
            if (finished != null) return

            val current = runCatching { kavitaClient.getSeriesMetadata(seriesId) }.getOrNull()
            if (current != null && current != before) {
                callerMovedOn.set(true)
                logger.info { "Kavita saved metadata for series ${seriesId.value}; not waiting for its database cleanup" }
                return
            }
        }
    }

    // Kavita rejects (400) a name or localized name that another series in the
    // library already uses, or whose change would split folders merged under the
    // current name into a new series. The message does not say which field was
    // rejected, so retry without the new name, then without the new localized
    // name, then without either, instead of failing the whole update. Kavita
    // validates before saving, so a rejected request changes nothing.
    private suspend fun updateSeriesTitles(series: KavitaSeries, request: KavitaSeriesUpdateRequest) {
        val keepName = request.copy(name = null, nameLocked = series.nameLocked)
        val keepLocalizedName = request.copy(
            localizedName = series.localizedName,
            localizedNameLocked = series.localizedNameLocked
        )
        val keepBoth = keepName.copy(
            localizedName = series.localizedName,
            localizedNameLocked = series.localizedNameLocked
        )
        val attempts = listOf(request, keepName, keepLocalizedName, keepBoth).distinct()

        for ((index, attempt) in attempts.withIndex()) {
            try {
                kavitaClient.updateSeries(attempt)
                return
            } catch (e: ClientRequestException) {
                if (e.response.status != HttpStatusCode.BadRequest || index == attempts.lastIndex) throw e
                val reason = e.response.bodyAsText()
                logger.warn {
                    "Kavita rejected titles for series ${series.id.value} " +
                            "(name=${attempt.name}, localizedName=${attempt.localizedName}): " +
                            "$reason; retrying with fewer changes"
                }
            }
        }
    }

    override suspend fun deleteSeriesThumbnail(seriesId: MediaServerSeriesId, thumbnailId: MediaServerThumbnailId) {
        awaitPendingSeriesSave()
        val series = kavitaClient.getSeries(seriesId.toKavitaSeriesId())
        kavitaClient.updateSeries(series.toKavitaCoverResetRequest())
    }

    override suspend fun updateBookMetadata(bookId: MediaServerBookId, metadata: MediaServerBookMetadataUpdate) {
        awaitPendingSeriesSave()
        val currentChapter = getChapter(bookId.toKavitaChapterId(), reuseRecent = false)
        val request = metadata.toKavitaChapterMetadataUpdate(currentChapter)

        // Kavita writes a chapter's people role by role even when nothing changed, which is slow on a busy database
        if (!request.changes(currentChapter)) {
            logger.info { "Chapter ${currentChapter.id} already has this metadata; not saving it again" }
            return
        }
        retryWrite("saving chapter ${currentChapter.id}") { kavitaClient.updateChapterMetadata(request) }
    }

    override suspend fun deleteBookThumbnail(bookId: MediaServerBookId, thumbnailId: MediaServerThumbnailId) {}

    // Clearing a cover in Kavita queues a rebuild of every cover in the series, so clearing one per chapter queued
    // one full rebuild per chapter, several running at once on long series. Instead, unlock the covers komf set by
    // saving the current image again without the lock, which queues nothing, and let resetSeriesMetadata queue a
    // single rebuild at the end. That rebuild replaces every unlocked cover with the one from the files.
    override suspend fun resetBookMetadata(bookId: MediaServerBookId, bookName: String, bookNumber: Int?) {
        awaitPendingSeriesSave()
        val chapter = getChapter(bookId.toKavitaChapterId(), reuseRecent = false)
        val volume = getVolume(chapter.volumeId)

        if (chapter.coverImageLocked) {
            // Saving a chapter cover also unlocks its volume's cover
            val cover = runCatching { kavitaClient.getChapterCover(chapter.id) }.getOrNull()
            retryWrite("unlocking the cover of chapter ${chapter.id}") {
                if (cover != null) kavitaClient.uploadChapterCover(chapter.id, cover, lockCover = false)
                else kavitaClient.resetChapterLock(chapter.id)
            }
        } else if (!volume.holdsLooseChapters() && unlockedVolume != volume.id) {
            // Kavita does not report whether a volume cover is locked, so unlock each volume komf may have covered
            val cover = runCatching { kavitaClient.getVolumeCover(volume.id) }.getOrNull()
            if (cover != null) retryWrite("unlocking the cover of volume ${volume.id.value}") {
                kavitaClient.uploadVolumeCover(volume.id, cover, lockCover = false)
            }
            unlockedVolume = volume.id
        }
    }

    override suspend fun resetSeriesMetadata(seriesId: MediaServerSeriesId, seriesName: String) {
        awaitPendingSeriesSave()
        unlockedVolume = null
        val series = kavitaClient.getSeries(seriesId.toKavitaSeriesId())
        updateSeriesTitles(series, series.toKavitaResetRequest())
        kavitaClient.refreshSeriesCovers(series.libraryId, series.id)
        val oldMetadata = kavitaClient.getSeriesMetadata(series.id)
        saveSeriesMetadata(oldMetadata, kavitaSeriesResetRequest(series.id))
    }

    override suspend fun uploadSeriesThumbnail(
        seriesId: MediaServerSeriesId,
        thumbnail: Image,
        selected: Boolean,
        lock: Boolean
    ): MediaServerSeriesThumbnail? {
        awaitPendingSeriesSave()
        kavitaClient.uploadSeriesCover(seriesId.toKavitaSeriesId(), thumbnail, lock)
        return null
    }

    override suspend fun uploadBookThumbnail(
        bookId: MediaServerBookId,
        thumbnail: Image,
        selected: Boolean,
        lock: Boolean
    ): MediaServerBookThumbnail? {
        awaitPendingSeriesSave()
        val chapter = getChapter(bookId.toKavitaChapterId(), reuseRecent = true)
        val volume = getVolume(chapter.volumeId)

        // Kavita keeps chapters that belong to no volume, such as comic issues, in one loose-leaf volume and specials in
        // another, so a volume cover there would be whichever book was updated last. Give those books their own cover
        if (chapter.isSpecial || volume.holdsLooseChapters()) {
            retryWrite("saving the cover of chapter ${chapter.id}") {
                kavitaClient.uploadChapterCover(chapter.id, thumbnail, lock)
            }
        } else {
            retryWrite("saving the cover of volume ${volume.id.value}") {
                kavitaClient.uploadVolumeCover(chapter.volumeId, thumbnail, lock)
            }
        }
        return null
    }

    override suspend fun refreshMetadata(libraryId: MediaServerLibraryId, seriesId: MediaServerSeriesId) {
        kavitaClient.scanLibrary(libraryId.toKavitaLibraryId())
        kavitaClient.scanSeries(libraryId.toKavitaLibraryId(), seriesId.toKavitaSeriesId())
    }
}


// Kavita's ParserConstants.LooseLeafVolumeNumber and SpecialVolumeNumber
private const val looseLeafVolumeNumber = -100_000f
private const val specialVolumeNumber = 100_000f

private fun KavitaVolume.holdsLooseChapters() = minNumber == looseLeafVolumeNumber || minNumber == specialVolumeNumber

// Kavita's StringExtensions.ToNormalized, which it uses to match people, genres and tags
private val kavitaNormalizeRegex = Regex("[^\\p{L}0-9+!＊！＋]")
private fun String.toKavitaNormalized() = kavitaNormalizeRegex.replace(this, "").lowercase()

private fun normalizedWebLinks(links: String?) =
    links.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

// Whether saving the request would change the chapter, compared the way Kavita compares it. Locks are left out
// because the request copies them from the chapter.
private fun KavitaChapterMetadataUpdateRequest.changes(current: KavitaChapter): Boolean {
    fun names(people: Collection<KavitaAuthor>) = people.map { it.name.toKavitaNormalized() }.toSet()
    fun titles(titles: Collection<String>) = titles.map { it.toKavitaNormalized() }.toSet()

    return summary.orEmpty().trim() != current.summary.orEmpty().trim() ||
            titles(genres.map { it.title }) != titles(current.genres.map { it.title }) ||
            titles(tags.map { it.title }) != titles(current.tags.map { it.title }) ||
            ageRating != current.ageRating ||
            language.orEmpty() != current.language.orEmpty() ||
            normalizedWebLinks(weblinks) != normalizedWebLinks(current.webLinks) ||
            isbn != current.isbn ||
            releaseDate != current.releaseDate ||
            titleName != current.titleName ||
            sortOrder != current.sortOrder ||
            names(writers) != names(current.writers) ||
            names(coverArtists) != names(current.coverArtists) ||
            names(publishers) != names(current.publishers) ||
            names(characters) != names(current.characters) ||
            names(pencillers) != names(current.pencillers) ||
            names(inkers) != names(current.inkers) ||
            names(imprints) != names(current.imprints) ||
            names(colorists) != names(current.colorists) ||
            names(letterers) != names(current.letterers) ||
            names(editors) != names(current.editors) ||
            names(translators) != names(current.translators) ||
            names(teams) != names(current.teams) ||
            names(locations) != names(current.locations)
}

private fun KavitaSeries.toMediaServerSeries(metadata: KavitaSeriesMetadata, bookCount: Int): MediaServerSeries {
    return MediaServerSeries(
        id = MediaServerSeriesId(id.value.toString()),
        libraryId = MediaServerLibraryId(libraryId.toString()),
        name = originalName,
        booksCount = bookCount,
        metadata = metadata.toMediaServerSeriesMetadata(this),
        url = folderPath,
        deleted = false,
    )
}

private fun KavitaChapter.toMediaServerBook(volume: KavitaVolume): MediaServerBook {
    val filePath = Path.of(files.first().filePath)
    val fileName = filePath.fileName.nameWithoutExtension

    return MediaServerBook(
        id = MediaServerBookId(id.value.toString()),
        seriesId = MediaServerSeriesId(volume.seriesId.toString()),
        libraryId = null,
        seriesTitle = title,
        name = fileName,
        url = filePath.toString(),
        number = number?.toIntOrNull() ?: 0,
        oneshot = false,
        metadata = toMediaServerBookMetadata(),
        deleted = false,
    )
}

private fun KavitaChapter.toMediaServerBookMetadata(): MediaServerBookMetadata {
    val authors = writers.map { MediaServerAuthor(it.name, AuthorRole.WRITER.name) } +
            coverArtists.map { MediaServerAuthor(it.name, AuthorRole.COVER.name) } +
            pencillers.map { MediaServerAuthor(it.name, AuthorRole.PENCILLER.name) } +
            letterers.map { MediaServerAuthor(it.name, AuthorRole.LETTERER.name) } +
            inkers.map { MediaServerAuthor(it.name, AuthorRole.INKER.name) } +
            colorists.map { MediaServerAuthor(it.name, AuthorRole.COLORIST.name) } +
            editors.map { MediaServerAuthor(it.name, AuthorRole.EDITOR.name) } +
            translators.map { MediaServerAuthor(it.name, AuthorRole.TRANSLATOR.name) }
    val authorsLock = sequenceOf(
        writerLocked,
        coverArtistLocked,
        pencillerLocked,
        lettererLocked,
        inkerLocked,
        coloristLocked,
        editorLocked,
        translatorLocked
    ).any { it } //TODO per role locks?

    return MediaServerBookMetadata(
        title = title,
        summary = summary?.ifBlank { null },
        number = number ?: "0",
        numberSort = number,
        releaseDate = releaseDate.date,
        authors = authors,
        tags = tags.map { it.title },
        isbn = isbn.ifBlank { null },
        links = emptyList(),

        titleLock = false,
        summaryLock = summaryLocked,
        numberLock = false,
        numberSortLock = false,
        releaseDateLock = false,
        authorsLock = authorsLock,
        tagsLock = tagsLocked,
        isbnLock = false,
        linksLock = false,
        charactersLock = characterLocked,
        teamsLock = teamLocked,
    )
}

private fun KavitaLibrary.toMediaServerLibrary() = MediaServerLibrary(
    id = MediaServerLibraryId(id.value.toString()),
    name = name,
    roots = folders
)

private fun KavitaSeriesMetadata.toMediaServerSeriesMetadata(series: KavitaSeries): MediaServerSeriesMetadata {
    val status = when (publicationStatus) {
        KavitaPublicationStatus.ONGOING -> SeriesStatus.ONGOING
        KavitaPublicationStatus.HIATUS -> SeriesStatus.HIATUS
        KavitaPublicationStatus.COMPLETED -> SeriesStatus.COMPLETED
        KavitaPublicationStatus.CANCELLED -> SeriesStatus.ABANDONED
        KavitaPublicationStatus.ENDED -> SeriesStatus.ENDED
    }
    val authors = writers.map { MediaServerAuthor(it.name, AuthorRole.WRITER.name) } +
            coverArtists.map { MediaServerAuthor(it.name, AuthorRole.COVER.name) } +
            pencillers.map { MediaServerAuthor(it.name, AuthorRole.PENCILLER.name) } +
            letterers.map { MediaServerAuthor(it.name, AuthorRole.LETTERER.name) } +
            inkers.map { MediaServerAuthor(it.name, AuthorRole.INKER.name) } +
            colorists.map { MediaServerAuthor(it.name, AuthorRole.COLORIST.name) } +
            editors.map { MediaServerAuthor(it.name, AuthorRole.EDITOR.name) } +
            translators.map { MediaServerAuthor(it.name, AuthorRole.TRANSLATOR.name) }

    val authorsLock = sequenceOf(
        writerLocked,
        coverArtistLocked,
        pencillerLocked,
        lettererLocked,
        inkerLocked,
        coloristLocked,
        editorLocked,
        translatorLocked
    ).any { it } //TODO per role locks?

    return MediaServerSeriesMetadata(
        status = status,
        title = series.name,
        titleSort = series.sortName,
        alternativeTitles = series.localizedName?.takeIf { it.isNotBlank() }
            ?.let { listOf(MediaServerAlternativeTitle("Localized", it)) }
            ?: emptyList(),
        summary = summary ?: "",
        readingDirection = null,
        publisher = null,
        alternativePublishers = publishers.map { it.name }.toSet(),
        ageRating = ageRating.ageRating,
        language = language,
        genres = genres.map { it.title },
        tags = tags.map { it.title },
        totalBookCount = if (totalCount == 0) null else totalCount,
        authors = authors,
        releaseYear = releaseYear,
        links = webLinks?.split(",")?.map { WebLink(it, it) } ?: emptyList(),

        statusLock = publicationStatusLocked,
        titleLock = series.nameLocked,
        titleSortLock = series.sortNameLocked,
        summaryLock = summaryLocked,
        readingDirectionLock = false,
        publisherLock = publisherLocked,
        ageRatingLock = ageRatingLocked,
        languageLock = languageLocked,
        genresLock = genresLocked,
        tagsLock = tagsLocked,
        totalBookCountLock = false,
        authorsLock = authorsLock,
        releaseYearLock = releaseYearLocked,
        alternativeTitlesLock = series.localizedNameLocked,
        linksLock = false,
        charactersLock = characterLocked,
        teamsLock = teamLocked,
    )
}

private fun MediaServerSeriesMetadataUpdate.toKavitaSeriesMetadataUpdate(currentMetadata: KavitaSeriesMetadata): KavitaSeriesMetadataUpdateRequest {
    val status = when (status) {
        SeriesStatus.ENDED -> KavitaPublicationStatus.ENDED
        SeriesStatus.ONGOING -> KavitaPublicationStatus.ONGOING
        SeriesStatus.ABANDONED -> KavitaPublicationStatus.CANCELLED
        SeriesStatus.HIATUS -> KavitaPublicationStatus.HIATUS
        SeriesStatus.COMPLETED -> KavitaPublicationStatus.COMPLETED
        null -> null
    }
    // Kavita has no primary publisher: it sorts publishers by name and its series
    // header shows only the first. Writing the alternatives as well would let the
    // alphabet, not the provider's choice (e.g. useOriginalPublisher), decide
    // which one is displayed, so they are only used when no publisher was chosen.
    val publishers =
        if (publisher == null && alternativePublishers == null) currentMetadata.publishers
        else listOfNotNull(publisher).ifEmpty { alternativePublishers?.toList() ?: emptyList() }
            .map { KavitaAuthor(id = 0, name = it) }.toSet()

    val authors = authors?.groupBy { it.role.lowercase() }
    val ageRating = ageRating
        ?.let { metadataRating ->
            KavitaAgeRating.entries
                .filter { it.ageRating != null }
                .sortedBy { it.ageRating }
                .firstOrNull { it.ageRating == it.ageRating!!.coerceAtLeast(metadataRating) }
                ?: KavitaAgeRating.ADULTS_ONLY
        }

    val metadata = KavitaSeriesMetadata(
        publicationStatus = status ?: currentMetadata.publicationStatus,
        summary = summary ?: currentMetadata.summary,
        publishers = publishers,
        genres = genres?.let { deduplicate(it) }?.map { KavitaGenre(id = 0, title = it) }?.toSet()
            ?: currentMetadata.genres,
        tags = tags?.let { deduplicate(it) }?.map { KavitaTag(id = 0, title = it) }?.toSet() ?: currentMetadata.tags,
        writers = authors
            ?.get(AuthorRole.WRITER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.writers } ?: currentMetadata.writers,
        coverArtists = authors
            ?.get(AuthorRole.COVER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.coverArtists } ?: currentMetadata.coverArtists,
        pencillers = authors
            ?.get(AuthorRole.PENCILLER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.pencillers } ?: currentMetadata.pencillers,
        inkers = authors
            ?.get(AuthorRole.INKER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.inkers } ?: currentMetadata.inkers,
        colorists = authors
            ?.get(AuthorRole.COLORIST.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.colorists } ?: currentMetadata.colorists,
        letterers = authors
            ?.get(AuthorRole.LETTERER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentMetadata.letterers } ?: currentMetadata.letterers,
        editors = authors
            ?.get(AuthorRole.EDITOR.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet() ?: currentMetadata.editors,
        translators = authors
            ?.get(AuthorRole.TRANSLATOR.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet() ?: currentMetadata.translators,
        ageRating = ageRating ?: currentMetadata.ageRating,
        language = language ?: currentMetadata.language,
        releaseYear = releaseYear ?: currentMetadata.releaseYear,
        webLinks = links?.joinToString(separator = ",") { it.url } ?: currentMetadata.webLinks,
        id = currentMetadata.id,
        seriesId = currentMetadata.seriesId,
        characters = characters?.map { KavitaAuthor(id = 0, name = it) }?.toSet() ?: currentMetadata.characters,
        imprints = currentMetadata.imprints,
        teams = teams?.map { KavitaAuthor(id = 0, name = it) }?.toSet() ?: currentMetadata.teams,
        locations = currentMetadata.locations,
        maxCount = currentMetadata.maxCount,
        totalCount = currentMetadata.totalCount,
        languageLocked = currentMetadata.languageLocked,
        summaryLocked = currentMetadata.summaryLocked,
        ageRatingLocked = currentMetadata.ageRatingLocked,
        publicationStatusLocked = currentMetadata.publicationStatusLocked,
        genresLocked = currentMetadata.genresLocked,
        tagsLocked = currentMetadata.tagsLocked,
        writerLocked = currentMetadata.writerLocked,
        characterLocked = currentMetadata.characterLocked,
        coloristLocked = currentMetadata.coloristLocked,
        editorLocked = currentMetadata.editorLocked,
        inkerLocked = currentMetadata.inkerLocked,
        imprintLocked = currentMetadata.imprintLocked,
        lettererLocked = currentMetadata.lettererLocked,
        pencillerLocked = currentMetadata.pencillerLocked,
        publisherLocked = currentMetadata.publisherLocked,
        translatorLocked = currentMetadata.translatorLocked,
        teamLocked = currentMetadata.teamLocked,
        locationLocked = currentMetadata.locationLocked,
        coverArtistLocked = currentMetadata.coverArtistLocked,
        releaseYearLocked = currentMetadata.releaseYearLocked
    )
    return KavitaSeriesMetadataUpdateRequest(metadata)
}

private val normalizeRegex = "[^\\p{L}0-9+!]".toRegex()
private fun deduplicate(values: Collection<String>) = values
    .map { normalizeRegex.replace(it, "").trim().lowercase() to it }
    .distinctBy { (normalized, _) -> normalized }
    .map { (_, value) -> value }

private fun kavitaSeriesResetRequest(seriesId: KavitaSeriesId): KavitaSeriesMetadataUpdateRequest {
    val metadata = KavitaSeriesMetadata(
        id = 0,
        seriesId = seriesId,
        summary = "",
        genres = emptySet(),
        tags = emptySet(),
        writers = emptySet(),
        coverArtists = emptySet(),
        publishers = emptySet(),
        characters = emptySet(),
        pencillers = emptySet(),
        inkers = emptySet(),
        imprints = emptySet(),
        colorists = emptySet(),
        letterers = emptySet(),
        editors = emptySet(),
        translators = emptySet(),
        teams = emptySet(),
        locations = emptySet(),
        ageRating = UNKNOWN,
        releaseYear = 0,
        language = "",
        maxCount = 0,
        totalCount = 0,
        publicationStatus = KavitaPublicationStatus.ONGOING,
        webLinks = "",

        languageLocked = false,
        summaryLocked = false,
        ageRatingLocked = false,
        publicationStatusLocked = false,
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
        releaseYearLocked = false,
    )
    return KavitaSeriesMetadataUpdateRequest(metadata)
}

// Every title komf writes is locked. Kavita's scanner rewrites an unlocked sort
// name and localized name whenever it rescans the series, and on a rename it
// derives an unlocked sort name from the new name instead of using the one sent.
// Kavita reports these locks back as titleLock/titleSortLock, so komf will not
// overwrite them on a later identify either; a reset unlocks them again.
private fun KavitaSeries.toKavitaTitleUpdate(newName: String?, newSortName: String?, newLocalizedName: String?) =
    KavitaSeriesUpdateRequest(
        id = id,
        name = newName?.trim(),
        sortName = newSortName?.trim() ?: sortName,
        localizedName = newLocalizedName?.trim() ?: localizedName,
        nameLocked = nameLocked || newName != null,
        sortNameLocked = sortNameLocked || newSortName != null,
        localizedNameLocked = localizedNameLocked || newLocalizedName != null,

        coverImageLocked = coverImageLocked
    ).withCurrentExternalIds(this)

// Reverts what komf writes through toKavitaTitleUpdate, matching the Komga reset:
// the name goes back to the one Kavita's scanner parsed (originalName, which the
// scanner still matches files by), the sort name follows it, and the localized
// name is cleared (left null, which Kavita stores as-is).
private fun KavitaSeries.toKavitaResetRequest() = KavitaSeriesUpdateRequest(
    id = id,
    name = originalName,
    localizedName = null,
    sortName = originalName,
    nameLocked = false,
    sortNameLocked = false,
    localizedNameLocked = false,

    coverImageLocked = false
).withCurrentExternalIds(this)

// Only resets the cover; titles and their locks are sent back unchanged.
private fun KavitaSeries.toKavitaCoverResetRequest() = KavitaSeriesUpdateRequest(
    id = id,
    localizedName = localizedName,
    sortName = sortName,
    nameLocked = nameLocked,
    sortNameLocked = sortNameLocked,
    localizedNameLocked = localizedNameLocked,

    coverImageLocked = false
).withCurrentExternalIds(this)

private fun MediaServerBookMetadataUpdate.toKavitaChapterMetadataUpdate(currentChapter: KavitaChapter): KavitaChapterMetadataUpdateRequest {
    val authors = authors?.groupBy { it.role.lowercase() }
    return KavitaChapterMetadataUpdateRequest(
        id = currentChapter.id,
        summary = summary ?: currentChapter.summary,
        genres = currentChapter.genres,
        tags = tags?.let { deduplicate(it) }?.map { KavitaTag(id = 0, title = it) } ?: currentChapter.tags,
        ageRating = currentChapter.ageRating,
        language = currentChapter.language,
        weblinks = links?.joinToString(",") { it.url } ?: currentChapter.webLinks,
        isbn = isbn ?: currentChapter.isbn,
        releaseDate = releaseDate?.atTime(LocalTime(0, 0, 0)) ?: currentChapter.releaseDate,
        titleName = title ?: currentChapter.titleName,
        sortOrder = numberSort ?: currentChapter.sortOrder,
        writers = authors
            ?.get(AuthorRole.WRITER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.writers } ?: currentChapter.writers,
        coverArtists = authors
            ?.get(AuthorRole.COVER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.coverArtists } ?: currentChapter.coverArtists,
        pencillers = authors
            ?.get(AuthorRole.PENCILLER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.pencillers } ?: currentChapter.pencillers,
        inkers = authors
            ?.get(AuthorRole.INKER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.inkers } ?: currentChapter.inkers,
        colorists = authors
            ?.get(AuthorRole.COLORIST.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.colorists } ?: currentChapter.colorists,
        letterers = authors
            ?.get(AuthorRole.LETTERER.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.letterers } ?: currentChapter.letterers,
        editors = authors
            ?.get(AuthorRole.EDITOR.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.editors } ?: currentChapter.editors,
        translators = authors
            ?.get(AuthorRole.TRANSLATOR.name.lowercase())
            ?.map { KavitaAuthor(id = 0, name = it.name) }?.toSet()
            ?.ifEmpty { currentChapter.translators } ?: currentChapter.translators,
        imprints = currentChapter.imprints,
        publishers = currentChapter.publishers,
        characters = characters?.map { KavitaAuthor(id = 0, name = it) } ?: currentChapter.characters,
        teams = teams?.map { KavitaAuthor(id = 0, name = it) } ?: currentChapter.teams,
        locations = currentChapter.locations,
        ageRatingLocked = currentChapter.ageRatingLocked,
        genresLocked = currentChapter.genresLocked,
        tagsLocked = currentChapter.tagsLocked,
        writerLocked = currentChapter.writerLocked,
        characterLocked = currentChapter.characterLocked,
        coloristLocked = currentChapter.coloristLocked,
        editorLocked = currentChapter.editorLocked,
        inkerLocked = currentChapter.inkerLocked,
        imprintLocked = currentChapter.imprintLocked,
        lettererLocked = currentChapter.lettererLocked,
        pencillerLocked = currentChapter.pencillerLocked,
        publisherLocked = currentChapter.publisherLocked,
        translatorLocked = currentChapter.translatorLocked,
        teamLocked = currentChapter.teamLocked,
        locationLocked = currentChapter.locationLocked,
        coverArtistLocked = currentChapter.coverArtistLocked,
        languageLocked = currentChapter.languageLocked,
        summaryLocked = currentChapter.summaryLocked,
        // TODO
        titleNameLocked = false,
        isbnLocked = false,
        releaseDateLocked = false,
        sortOrderLocked = false
    )
}
