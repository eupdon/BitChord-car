package com.music.bitchord.car

import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.ShelfLayout
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.withoutRepeatsOf
import com.music.bitchord.data.model.withoutVideos
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Home for the car browser.
 *
 * The browser is display-only: it asks for a feed and gets plain display rows,
 * then sends back a shelf/index pair when the driver taps a card. The real
 * [Song] is rebuilt here, on the phone, out of the shelf we cached — the same
 * place the Innertube session and the account's history already live.
 *
 * The rows are assembled exactly as the app's Home tab does it: the dedicated
 * recent-history shelf first, then FEmusic_home, then the two supplement browse
 * pages, with repeated titles and repeated browse collections filtered out.
 * The core feed's continuation is kept so the browser can keep scrolling.
 */
object CarHomeGateway {

    /** A short, lock-guarded read of the feed the browser is looking at. */
    private val lock = Mutex()

    /** Shelves the browser was last handed, addressed by index from `home.play`. */
    @Volatile
    private var shelves: List<HomeShelf> = emptyList()

    /** The unfiltered feed behind [shelves], used to spot repeats on the next page. */
    private var feedShelves: List<HomeShelf> = emptyList()

    /** FEmusic_home's own token for the next page, or null once exhausted. */
    private var continuation: String? = null

    /** Titles already published in [feedShelves], compared case-insensitively. */
    private val seenTitles = mutableSetOf<String>()

    suspend fun load(): HomeDataDto = withContext(Dispatchers.IO) {
        lock.withLock {
            val hideRecents = AppSettings.hideRecents.value
            val hideVideos = AppSettings.hideHomeVideos.value

            // Each source is independent: a signed-out or failing endpoint
            // leaves the rest of the feed intact rather than blanking Home.
            val (recent, feed, supplements) = coroutineScope {
                val recentJob = async {
                    runCatching { YtMusicRepository.homeRecentlyPlayed().getOrNull() }.getOrNull()
                }
                val feedJob = async {
                    runCatching { YtMusicRepository.home().getOrNull() }.getOrNull()
                }
                val supplementJobs = YtMusicRepository.HOME_SUPPLEMENT_BROWSE_IDS.map { browseId ->
                    async {
                        runCatching {
                            YtMusicRepository.homeSupplement(browseId).getOrNull().orEmpty()
                        }.getOrDefault(emptyList())
                    }
                }
                Triple(recentJob.await(), feedJob.await(), supplementJobs.awaitAll())
            }

            val combined = mutableListOf<HomeShelf>()
            seenTitles.clear()

            // The dedicated history endpoint wins over YouTube's own stale
            // "Recents" shelf, so it is published before the core feed and its
            // title is remembered first.
            if (recent != null && recent.items.isNotEmpty()) {
                val history = recent.copy(layout = ShelfLayout.LIST)
                combined += history
                seenTitles += history.title.lowercase(Locale.ROOT)
            }

            val core = feed?.shelves.orEmpty()
                .withoutRepeatsOf(combined)
                .filter { seenTitles.add(it.title.lowercase(Locale.ROOT)) }
            combined += core

            // New releases and Explore overlap with each other and with Home
            // under different headings; the same repeat check the app uses
            // keeps only the first copy.
            supplements.forEach { batch ->
                val added = batch.withoutRepeatsOf(combined)
                    .filter { seenTitles.add(it.title.lowercase(Locale.ROOT)) }
                combined += added
            }

            feedShelves = combined.toList()
            shelves = visible(combined, hideRecents, hideVideos)
            continuation = feed?.continuation
            dto()
        }
    }

    /** The next page of FEmusic_home, appended behind the shelves already shown. */
    suspend fun more(): HomeDataDto = withContext(Dispatchers.IO) {
        lock.withLock {
            val token = continuation ?: return@withLock dto(emptyList())
            val feed = runCatching { YtMusicRepository.moreHome(token).getOrNull() }.getOrNull()
                ?: return@withLock dto(emptyList())

            val hideRecents = AppSettings.hideRecents.value
            val hideVideos = AppSettings.hideHomeVideos.value
            val added = feed.shelves
                .withoutRepeatsOf(feedShelves)
                .filter { seenTitles.add(it.title.lowercase(Locale.ROOT)) }
            val visibleAdded = visible(added, hideRecents, hideVideos)

            if (added.isNotEmpty()) {
                feedShelves = feedShelves + added
                shelves = shelves + visibleAdded
            }
            // A page with nothing new means the feed looped back on itself
            // rather than ran dry with a token still attached; stop there.
            continuation = feed.continuation.takeIf { added.isNotEmpty() }
            // Only the new page: the browser already holds the shelves above.
            dto(visibleAdded)
        }
    }

    /** Turn a tapped card back into a playable track using only phone-side data. */
    fun playable(shelf: Int, item: Int): Song? {
        val found = shelves.getOrNull(shelf)?.items?.getOrNull(item) ?: return null
        val videoId = found.videoId
        if (videoId.isNullOrBlank()) return null
        return Song(
            videoId = videoId,
            title = found.title,
            artist = found.subtitle,
            thumbnailUrl = found.thumbnailUrl,
            isVideo = found.isVideo,
        )
    }

    /** What the app's visible Home page leaves out, according to its settings. */
    private fun visible(
        source: List<HomeShelf>,
        hideRecents: Boolean,
        hideVideos: Boolean,
    ): List<HomeShelf> = source
        .let { if (hideRecents) it.filterNot { shelf -> shelf.title == YtMusicRepository.RECENT_TITLE } else it }
        .let { if (hideVideos) it.withoutVideos() else it }

    private fun dto(source: List<HomeShelf> = shelves) = HomeDataDto(
        shelves = source.map { shelf ->
            HomeShelfDto(
                title = shelf.title,
                subtitle = shelf.subtitle,
                layout = shelf.layout.name,
                items = shelf.items.map { it.toDto() },
            )
        },
        hasMore = continuation != null,
    )

    private fun ShelfItem.toDto() = HomeItemDto(
        title = title,
        subtitle = subtitle,
        thumbnailUrl = thumbnailUrl,
        videoId = videoId.orEmpty(),
        browseId = browseId.orEmpty(),
        isVideo = isVideo,
    )
}
