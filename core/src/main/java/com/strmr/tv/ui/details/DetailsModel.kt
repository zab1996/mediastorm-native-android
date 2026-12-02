package com.strmr.tv.ui.details

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.strmr.tv.api.ApiClient
import com.strmr.tv.api.ApiError
import com.strmr.tv.api.CastMember
import com.strmr.tv.api.DetailsTarget
import com.strmr.tv.api.Episode
import com.strmr.tv.api.EpisodeRef
import com.strmr.tv.api.ResumeState
import com.strmr.tv.api.Season
import com.strmr.tv.api.SeriesOrdering
import com.strmr.tv.api.SourceResult
import com.strmr.tv.api.StartPoint
import com.strmr.tv.api.Title
import com.strmr.tv.api.TrailerList
import com.strmr.tv.api.collectionMovies
import com.strmr.tv.api.detailsBundle
import com.strmr.tv.api.formatRuntime
import com.strmr.tv.api.libraryMatches
import com.strmr.tv.api.setSeriesOrdering
import com.strmr.tv.api.setWatched
import com.strmr.tv.home.CardBadge
import com.strmr.tv.home.ReleaseBadge
import com.strmr.tv.library.LibraryVersion
import com.strmr.tv.library.LibraryVersions
import com.strmr.tv.player.ManualSourceTracks
import com.strmr.tv.player.PlaybackCoordinator
import com.strmr.tv.player.PrequeuePick
import com.strmr.tv.player.PlaybackRequest
import com.strmr.tv.player.playLibrary
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A details page's data and decisions, from one `/details-bundle` call: metadata, seasons
 * with per-episode watched / resume, the up-next episode and the server's resume decision
 * (no client thresholds). Reloaded after playback to refresh progress.
 */
class DetailsModel(val target: DetailsTarget) {
    var title by mutableStateOf<Title?>(null)
        private set
    var seasons by mutableStateOf<List<Season>>(emptyList())
        private set
    var selectedSeason by mutableStateOf<Int?>(null)
    /** The episode the primary button plays: the server's up-next episode, else the first one. */
    var primaryEpisode by mutableStateOf<Episode?>(null)
        private set
    /** The episode spoiler blurring counts from (see [EpisodePrivacy.currentEpisode]). */
    var privacyEpisode by mutableStateOf<Episode?>(null)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var trailers by mutableStateOf<TrailerList?>(null)
        private set
    /** The bundle's `inWatchlist` (null on older servers); WatchlistStore layers toggles on top. */
    var serverInWatchlist by mutableStateOf<Boolean?>(null)
        private set
    /** The bundle's movie `watched` (null on older servers or for series). */
    var movieWatched by mutableStateOf<Boolean?>(null)
        private set
    /** Watched changes made here, shown until the reload after the write lands (by episode ID). */
    val watchedOverrides = mutableStateMapOf<String, Boolean>()
    var watchedError by mutableStateOf<String?>(null)
        private set
    /** More Like This (the bundle's, de-duplicated). */
    var similar by mutableStateOf<List<Title>>(emptyList())
        private set
    /** Movies: the rest of the movie's collection, in release order. */
    var collectionMovies by mutableStateOf<List<Title>>(emptyList())
        private set
    /** Series: the episode orderings on offer (more than one = a choice in More). */
    var orderings by mutableStateOf<List<SeriesOrdering>>(emptyList())
        private set
    /** The ordering the seasons are in, as the server reported it. */
    private var activeOrdering by mutableStateOf<String?>(null)
    /** The ordering picked this visit, asked for explicitly on reload (as the Expo app does). */
    private var pickedOrdering by mutableStateOf<String?>(null)
    private var watchedBusy = false
    // State, so the primary button follows a reload after playback (a movie's page has nothing
    // else that changes then).
    private var upNext by mutableStateOf<EpisodeRef?>(null)
    /** Server resume decision for the movie, or for `upNext`. */
    private var resume by mutableStateOf<ResumeState?>(null)
    /** Fixed per page, so the stream-start art order doesn't reshuffle between plays. */
    private val artSeed = Random.nextLong()
    /**
     * The title's copies in the profile's local, Plex and Jellyfin libraries (null: none, or not
     * looked up yet). They win over the prequeue: Play plays a single copy straight away and asks
     * which one when there are several ([playChoice], with Stream Instead), as the Expo app does.
     * Versions lists them all, and Choose Source lists them above the stream results.
     */
    var library by mutableStateOf<LibraryVersions?>(null)
        private set
    /** Completes once the libraries have been asked (with the copies, or null). */
    private val libraryLookup = CompletableDeferred<LibraryVersions?>()

    /** Looks the title up in the libraries, once per page (not on every reload after playback). */
    suspend fun loadLibrary() {
        if (libraryLookup.isCompleted) return
        val versions = runCatching { LibraryVersions.of(ApiClient.libraryMatches(target)) }.getOrNull()?.takeUnless { it.isEmpty }
        library = versions
        libraryLookup.complete(versions)
    }

    /** The Quality action: the presets offered for the title and the active one. */
    val quality = QualityPresetState(target) { primaryEpisode }

    /** Play found several copies: the details page lists them to pick from (null: no question). */
    var playChoice by mutableStateOf<PlayChoice?>(null)

    data class PlayChoice(val episode: Episode?, val start: StartPoint?, val picks: PrequeuePick?)

    /** The copies of a movie (no episode) or of one episode, in the server's order. */
    fun libraryVersions(episode: Episode?): List<LibraryVersion> {
        val all = library ?: return emptyList()
        return if (episode == null) { if (target.isMovie) all.movie else emptyList() } else all.versions(episode.seasonNumber, episode.episodeNumber)
    }

    /** The copies of what the primary button plays. */
    val primaryVersions: List<LibraryVersion> get() = libraryVersions(if (target.isMovie) null else primaryEpisode)

    /**
     * The copies Play may take for a movie or episode: [libraryVersions] unless another preset is
     * picked for the title (then none, Play streams). Versions still lists them all.
     */
    fun playableVersions(episode: Episode?): List<LibraryVersion> {
        val all = library?.allowedBy(quality.libraryRule) ?: return emptyList()
        return if (episode == null) { if (target.isMovie) all.movie else emptyList() } else all.versions(episode.seasonNumber, episode.episodeNumber)
    }

    /** Specials last, so the season chips open on real seasons. */
    val visibleSeasons: List<Season> get() = seasons.filter { it.number > 0 } + seasons.filter { it.number == 0 }
    val currentSeason: Season? get() = visibleSeasons.firstOrNull { it.number == selectedSeason } ?: visibleSeasons.firstOrNull()

    suspend fun load() {
        com.strmr.tv.diagnostics.PerfLog.mark("details_open", target.name)
        try {
            val bundle = ApiClient.detailsBundle(target, pickedOrdering)
            if (target.isMovie) {
                title = bundle.movieDetails ?: throw ApiError.NotReady("Details unavailable")
            } else {
                val details = bundle.seriesDetails ?: throw ApiError.NotReady("Details unavailable")
                title = details.title
                seasons = details.seasons
                orderings = details.availableOrderings
                activeOrdering = details.activeOrdering
                upNext = bundle.upNextEpisode
                primaryEpisode = findPrimaryEpisode(details.seasons, bundle.upNextEpisode)
                privacyEpisode = EpisodePrivacy.currentEpisode(details.seasons, bundle.upNextEpisode)
                if (selectedSeason == null) selectedSeason = primaryEpisode?.seasonNumber
            }
            resume = bundle.resume
            trailers = bundle.trailers
            serverInWatchlist = bundle.inWatchlist
            movieWatched = bundle.watched
            similar = bundle.similar.orEmpty().distinctBy { it.id }
            watchedOverrides.clear()
            loadError = null
            com.strmr.tv.diagnostics.PerfLog.mark("details_loaded", target.name)
        } catch (e: Exception) {
            if (title == null) loadError = e.message
        }
        title?.collection?.let { c ->
            if (collectionMovies.isEmpty()) collectionMovies = runCatching { ApiClient.collectionMovies(c.id) }.getOrDefault(emptyList()).distinctBy { it.id }
        }
    }

    /** Only series with more than one ordering offer the choice. */
    val offersOrderings: Boolean get() = !target.isMovie && orderings.size > 1

    /** The ordering the page shows (the one picked this visit, else the server's). */
    val currentOrdering: SeriesOrdering?
        get() = (pickedOrdering ?: activeOrdering).let { type -> orderings.firstOrNull { it.type == type } }

    /**
     * Shows the page in [ordering] (asked for explicitly, so a failed save still applies for the
     * visit) and saves it for the profile. Season numbers mean something else in the new
     * ordering, so the season chips start again from Up Next's.
     */
    suspend fun pickOrdering(ordering: SeriesOrdering) {
        if (ordering.type == currentOrdering?.type) return
        pickedOrdering = ordering.type
        selectedSeason = null
        val tvdbId = title?.tvdbId ?: target.tvdbId?.toLongOrNull()
        if (tvdbId != null) runCatching { ApiClient.setSeriesOrdering(tvdbId, ordering.type) }
        load()
    }

    /** The top-billed cast; the server already caps the list. */
    val cast: List<CastMember> get() = title?.credits?.cast.orEmpty().distinctBy { it.id }

    fun isWatched(episode: Episode): Boolean = watchedOverrides[episode.id] ?: (episode.watched == true)

    /** Series: none / some / all aired regular-season episodes watched (the Expo rule). */
    val seriesWatchState: WatchState
        get() {
            val aired = seasons.filter { it.number > 0 }.flatMap { it.episodes }.filter(::hasAired)
            val watched = aired.count(::isWatched)
            return when {
                watched == 0 -> WatchState.NONE
                watched == aired.size -> WatchState.COMPLETE
                else -> WatchState.PARTIAL
            }
        }

    /** Repeat presses while a change is in flight are ignored. */
    suspend fun toggleMovieWatched() {
        if (watchedBusy) return
        watchedBusy = true
        val watched = movieWatched != true
        try {
            ApiClient.setWatched(watched, target)
            movieWatched = watched
            watchedError = null
            com.strmr.tv.library.TitleActions.changed()
        } catch (e: Exception) {
            watchedError = e.message
        } finally {
            watchedBusy = false
        }
    }

    suspend fun toggleWatched(episode: Episode) {
        val watched = !isWatched(episode)
        watchedOverrides[episode.id] = watched
        try {
            ApiClient.setWatched(watched, listOf(episode), target)
            watchedError = null
            com.strmr.tv.library.TitleActions.changed()
        } catch (e: Exception) {
            watchedOverrides.remove(episode.id)
            watchedError = e.message
        }
    }

    /** Where to resume, per the server's `resume.eligible` decision. */
    fun resumePoint(episode: Episode?): StartPoint? {
        if (episode == null) return resume?.startPoint
        episode.resume?.let { return it.startPoint }
        val next = upNext ?: return null
        return if (isUpNext(episode, next)) resume?.startPoint else null
    }

    /** How far through the resume point is (0–1), for the primary button's fill. */
    fun resumeFraction(episode: Episode?): Float {
        if (episode == null) return resume?.fraction ?: 0f
        episode.resume?.let { return it.fraction }
        val next = upNext ?: return 0f
        return if (isUpNext(episode, next)) resume?.fraction ?: 0f else 0f
    }

    /**
     * The episode / resume point the primary button plays, and its label. The resume time is the
     * button's focus caption and its fill, not part of the label.
     */
    data class Primary(val episode: Episode?, val start: StartPoint?, val label: String)

    val primary: Primary?
        get() {
            if (target.isMovie) {
                val at = resumePoint(null)
                return if (at != null) Primary(null, at, "Resume") else Primary(null, null, "Play")
            }
            val ep = primaryEpisode ?: return null
            val at = resumePoint(ep)
            return if (at != null) Primary(ep, at, "Resume ${ep.code}") else Primary(ep, null, "Play ${ep.code}")
        }

    /**
     * Play, through the library when it has the movie or episode: one copy plays, several are
     * listed to pick from. A press while the lookups (library, presets) are still running waits
     * for them, so a library title never starts a search by mistake, nor plays its copy when
     * another preset is picked for it.
     */
    fun play(episode: Episode?, start: StartPoint?, picks: PrequeuePick? = null) {
        if (libraryLookup.isCompleted && (library == null || quality.choices != null || target.fromLibrary)) {
            return playOrAsk(episode, start, picks, library)
        }
        MainScope().launch {
            val found = withTimeoutOrNull(8_000) { libraryLookup.await() }
            if (found != null) quality.awaitLoaded()
            playOrAsk(episode, start, picks, found)
        }
    }

    private fun playOrAsk(episode: Episode?, start: StartPoint?, picks: PrequeuePick?, found: LibraryVersions?) {
        // The copies Play may take: none once another preset is picked for the title (the server
        // decides the same for every other client).
        val versions = found?.allowedBy(quality.libraryRule)
        val copies = if (episode == null && !target.isMovie) emptyList()
                     else versions?.versions(episode?.seasonNumber, episode?.episodeNumber).orEmpty()
        if (copies.size > 1) {
            playChoice = PlayChoice(episode, start, picks)
            return
        }
        PlaybackCoordinator.play(request(episode, start).copy(library = versions), picks)
    }

    /** Stream Instead, from the list Play opened: the prequeue, with no library copy for this title or the episodes after it. */
    fun streamInstead(choice: PlayChoice) =
        PlaybackCoordinator.play(request(choice.episode, choice.start).copy(library = null, noLibraryCopy = true), choice.picks)

    /** A copy picked in Versions. */
    fun playVersion(version: LibraryVersion, episode: Episode?, start: StartPoint?) =
        PlaybackCoordinator.playLibrary(request(episode, start), version)

    fun play(source: SourceResult, episode: Episode?, start: StartPoint?, manual: ManualSourceTracks? = null) =
        PlaybackCoordinator.play(request(episode, start), source, manual)

    fun request(episode: Episode?, start: StartPoint?): PlaybackRequest {
        val primaryBackdrop = title?.backdrop?.url ?: target.backdropUrl
        val alternates = title?.backdrops?.map { it.url }.orEmpty()
        val art = (listOfNotNull(primaryBackdrop) + alternates).distinct().shuffled(Random(artSeed))
        return PlaybackRequest(
            title = target,
            episode = episode?.let(::episodeInfo),
            start = start,
            backdrops = listOfNotNull(episode?.image?.url) + art,
            logoUrl = title?.logo?.url ?: target.logoUrl,
            following = episode?.let { airedEpisodes(it) }.orEmpty(),
            library = library?.allowedBy(quality.libraryRule),
        )
    }

    private fun episodeInfo(e: Episode) = PlaybackRequest.EpisodeInfo(
        e.seasonNumber, e.episodeNumber, e.absoluteEpisodeNumber, e.name, e.itemId, e.image?.url, e.overview, e.numbering,
    )

    /** The aired regular-season episodes after `after`, for Up Next. */
    private fun airedEpisodes(after: Episode): List<PlaybackRequest.EpisodeInfo> {
        val regular = seasons.filter { it.number > 0 }.sortedBy { it.number }.flatMap { it.episodes }
        val index = regular.indexOfFirst { it.id == after.id }
        if (index < 0) return emptyList()
        return regular.drop(index + 1).takeWhile(::hasAired).map(::episodeInfo)
    }

    /** The title's release badge, else (series) whether the episode Play targets has aired. */
    val headerBadge: CardBadge?
        get() {
            title?.let { t -> ReleaseBadge.forTitle(t.availability, t.status, t.releaseDate)?.let { return it } }
            if (target.isMovie) return null
            return primaryEpisode?.let { ReleaseBadge.forEpisode(it.airedDate) }?.let { CardBadge(it) }
        }

    val metadataLine: String
        get() {
            val parts = mutableListOf<String>()
            (title?.year ?: target.year)?.let { parts += it.toString() }
            title?.certification?.takeIf { it.isNotEmpty() }?.let { parts += it }
            formatRuntime(title?.runtimeMinutes)?.let { parts += it }
            if (seasons.isNotEmpty()) {
                val n = seasons.count { it.number > 0 }
                parts += if (n == 1) "1 Season" else "$n Seasons"
            }
            title?.genres?.takeIf { it.isNotEmpty() }?.let { parts += it.take(3).joinToString(", ") }
            return parts.joinToString("  ·  ")
        }

    enum class WatchState { NONE, PARTIAL, COMPLETE }

    companion object {
        /** Aired: no upcoming-release badge (only aired episodes are marked watched in bulk). */
        fun hasAired(episode: Episode): Boolean = ReleaseBadge.forEpisode(episode.airedDate) == null

        fun findPrimaryEpisode(seasons: List<Season>, upNext: EpisodeRef?): Episode? {
            if (upNext != null) {
                for (season in seasons) season.episodes.firstOrNull { isUpNext(it, upNext) }?.let { return it }
            }
            val first = seasons.firstOrNull { it.number > 0 } ?: seasons.firstOrNull()
            return first?.episodes?.firstOrNull()
        }

        fun isUpNext(episode: Episode, ref: EpisodeRef): Boolean {
            val a = episode.itemId
            val b = ref.itemId
            if (a != null && b != null) return a == b
            return episode.seasonNumber == ref.seasonNumber && episode.episodeNumber == ref.episodeNumber
        }
    }
}
