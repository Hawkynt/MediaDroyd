package com.hawkynt.mediadroyd.library

import com.hawkynt.mediadroyd.imaging.ImageFormats
import com.hawkynt.mediadroyd.library.disc.DiscTitles
import com.hawkynt.mediadroyd.nfo.ArtKind
import com.hawkynt.mediadroyd.nfo.EditDecisionList
import com.hawkynt.mediadroyd.nfo.EdlSkips
import com.hawkynt.mediadroyd.nfo.EpisodeRef
import com.hawkynt.mediadroyd.nfo.bareEpisodeFromName
import com.hawkynt.mediadroyd.nfo.MovieStacking
import com.hawkynt.mediadroyd.nfo.ReleaseName
import com.hawkynt.mediadroyd.nfo.episodeRefFromName
import com.hawkynt.mediadroyd.nfo.findArt
import com.hawkynt.mediadroyd.nfo.minAgeOf
import com.hawkynt.mediadroyd.nfo.NumberedEpisode
import com.hawkynt.mediadroyd.nfo.numberedEpisodes
import com.hawkynt.mediadroyd.nfo.parseEpisodeNfo
import com.hawkynt.mediadroyd.nfo.parseMovieNfo
import com.hawkynt.mediadroyd.nfo.parseSeasonNfo
import com.hawkynt.mediadroyd.nfo.parseShowNfo
import java.io.File

/**
 * Turns a library root folder into a [Library] by walking it the way a collector
 * organizes disks: a folder with a `tvshow.nfo` or `Season NN` subfolders is a
 * show, a folder with a `movie.nfo`, a single video or one multi-part movie is a movie, and
 * any other loose video that is not an episode is a movie too. Trailers and samples are skipped. A ripped disc — a
 * folder holding `VIDEO_TS` or `BDMV`, or a disc image (`.iso`) — is one movie, never the files inside it.
 *
 * Everything goes through [FsFile], so the same scan reads the device and every network or cloud
 * source, and runs — and is tested — as plain JVM code, no Android, no storage framework.
 */
object LibraryScanner {

    private val seasonDirName = Regex("(?i)^season[ ._-]*(\\d+)$")
    private val episodeToken = Regex("(?i)\\b(?:s\\d{1,2}[ ._-]?e\\d{1,3}|\\d{1,2}x(?!26[456]\\b)\\d{1,3})\\b")
    private val trailingYear = Regex("\\s((?:19|20)\\d{2})$")

    /** Scans a folder on the device. */
    fun scan(root: File): Library = scan(LocalFile(root))

    /** Scans a folder on the device, telling [onProgress] what it has found so far (see the [FsFile] one). */
    fun scan(root: File, progressEveryMs: Long = PROGRESS_EVERY_MS, onProgress: (Library) -> Unit): Library =
        scan(LocalFile(root), progressEveryMs, onProgress = onProgress)

    /** Scans a [Source]'s root, wherever it lives. */
    fun scan(root: FsFile): Library = scan(root, Long.MAX_VALUE) {}

    /**
     * Scans [root] and, while it walks, hands [onProgress] the library of the titles found so far — no oftener than
     * every [progressEveryMs] by [clock], and only when something new was found — so the walls fill as the scan
     * goes on. The reports never shrink; the result is the whole library, as [scan] without them.
     */
    fun scan(
        root: FsFile,
        progressEveryMs: Long,
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
        onProgress: (Library) -> Unit,
    ): Library {
        val movies = ArrayList<Movie>()
        val shows = ArrayList<Show>()
        var reportedAt = clock()
        var reportedCount = 0
        val found = found@{
            if (movies.size + shows.size == reportedCount) return@found
            val now = clock()
            if (now - reportedAt < progressEveryMs) return@found
            reportedAt = now
            reportedCount = movies.size + shows.size
            onProgress(libraryOf(movies, shows))
        }
        walk(root, movies, shows, isRoot = true, found)
        return libraryOf(movies, shows)
    }

    /** How often a scan reports by default: often enough to look alive, seldom enough not to churn the walls. */
    const val PROGRESS_EVERY_MS = 300L

    private fun libraryOf(movies: List<Movie>, shows: List<Show>) = Library(
        movies = MovieVersions.merge(movies).sortedBy { it.title.lowercase() },
        // Loose episodes found in a dump folder connect to the show folder
        // living elsewhere under the same name — one show, all its seasons.
        shows = mergeShowsByTitle(shows),
    )

    /** One show per title, its seasons gathered from wherever they were found. */
    internal fun mergeShowsByTitle(shows: List<Show>): List<Show> = shows
        .groupBy { it.title.lowercase() }
        .map { (_, group) -> if (group.size == 1) group[0] else mergeShows(group) }
        .sortedBy { it.title.lowercase() }

    internal fun mergeShows(group: List<Show>): Show {
        val seasons = group.flatMap { it.seasons }
            .groupBy { it.number }
            .map { (number, list) ->
                Season(
                    number,
                    list.flatMap { it.episodes }.distinctBy { it.videoPath }.sortedBy { it.number },
                    list.firstNotNullOfOrNull { it.posterPath },
                    list.firstNotNullOfOrNull { it.plot },
                )
            }
            .sortedBy { it.number }
        val primary = group.maxByOrNull {
            (if (it.year != null) 1 else 0) + (if (it.genres.isNotEmpty()) 1 else 0) + (if (it.plot != null) 1 else 0)
        } ?: group[0]
        return Show(
            title = primary.title,
            year = group.firstNotNullOfOrNull { it.year },
            genres = group.firstNotNullOfOrNull { it.genres.ifEmpty { null } } ?: emptyList(),
            path = primary.path,
            posterPath = group.firstNotNullOfOrNull { it.posterPath },
            minAge = group.firstNotNullOfOrNull { it.minAge },
            fanartPath = group.firstNotNullOfOrNull { it.fanartPath },
            plot = group.firstNotNullOfOrNull { it.plot },
            seasons = seasons,
            rating = group.firstNotNullOfOrNull { it.rating },
            studios = group.firstNotNullOfOrNull { it.studios.ifEmpty { null } } ?: emptyList(),
            premiered = group.firstNotNullOfOrNull { it.premiered },
            cast = group.firstNotNullOfOrNull { it.cast.ifEmpty { null } } ?: emptyList(),
        )
    }

    private fun walk(
        dir: FsFile,
        movies: MutableList<Movie>,
        shows: MutableList<Show>,
        isRoot: Boolean,
        found: () -> Unit,
    ) {
        val children = dir.listFiles()?.filter { !it.name.startsWith(".") } ?: return
        val files = children.filter { it.isFile }
        val structure = children.filter { it.isDirectory && DiscTitles.isDiscStructure(it.name) }
        val subDirs = children.filter { it.isDirectory } - structure.toSet()

        if (DiscTitles.isDiscFolder(structure.map { it.name })) {
            movies.add(parseDiscFolder(dir, files, structure))
            found()
            return
        }
        if (isShowDirectory(files, subDirs)) {
            parseShow(dir, files, subDirs)?.let { shows.add(it) }
            found()
            return
        }
        if (!isRoot && isMovieDirectory(files)) {
            parseMovieFolder(dir, files)?.let { movies.add(it) }
            found()
            return
        }
        // Multi-part movies lying loose (`Heat.CD1.avi`, `Heat.CD2.avi`) are one movie each.
        val looseVideos = files.filter { isVideo(it) && !isExtra(it) && episodeRefFromName(it.name) == null }
        val stacks = MovieStacking.stack(looseVideos.map { it.name })
        val stacked = stacks.flatMap { it.parts }.toSet()
        for (stack in stacks) {
            val parts = stack.parts.map { name -> looseVideos.first { it.name == name } }
            parseLooseMovie(parts.first(), files, parts, stack.title)?.let { movies.add(it) }
        }
        for (file in looseVideos) {
            if (file.name !in stacked) parseLooseMovie(file, files)?.let { movies.add(it) }
        }
        addLooseEpisodeShows(dir, files, shows)
        found()
        for (sub in subDirs) walk(sub, movies, shows, isRoot = false, found)
    }

    /**
     * In a mixed dump folder (`Incoming` and friends), episode-named videos group
     * into shows by the name they share before the `SxxExx` token — release junk
     * after the token is ignored, a trailing year becomes the show year.
     */
    private fun addLooseEpisodeShows(dir: FsFile, files: List<FsFile>, shows: MutableList<Show>) {
        val videos = files.filter { isVideo(it) && episodeRefFromName(it.name) != null }
        if (videos.isEmpty()) return
        val folderName = ReleaseName.parse(dir.name)
        val names = files.map { it.name }
        val art = findArt(names)
        videos.groupBy { showKeyFromName(it.nameWithoutExtension) ?: "" }.forEach { (key, group) ->
            val title = key.ifEmpty { folderName.title }
            val seasons = group.mapNotNull { video ->
                parseEpisode(video, names)?.let { ep -> episodeRefFromName(video.name)!!.season to ep }
            }.groupBy({ it.first }, { it.second })
                .map { (number, episodes) ->
                    Season(number, episodes.sortedBy { it.number }, seasonPoster(dir, names, number))
                }
                .sortedBy { it.number }
            if (seasons.isEmpty()) return@forEach
            shows.add(
                Show(
                    title = title,
                    year = folderName.year,
                    genres = emptyList(),
                    path = dir.path,
                    posterPath = art[ArtKind.Poster]?.let { dir.child(it).path },
                    fanartPath = art[ArtKind.Fanart]?.let { dir.child(it).path },
                    plot = null,
                    seasons = seasons,
                ),
            )
        }
    }

    /** The show name a scene-style file carries before its episode token. */
    private fun showKeyFromName(stem: String): String? {
        val match = episodeToken.find(stem) ?: return null
        var prefix = cleanSeparators(stem.substring(0, match.range.first))
        val year = trailingYear.find(prefix)
        if (year != null) prefix = cleanSeparators(prefix.substring(0, year.range.first))
        return prefix.ifEmpty { null }
    }

    private fun cleanSeparators(text: String): String =
        text.replace(Regex("[._\\-]+"), " ").replace(Regex("\\s{2,}"), " ").trim()

    private fun isVideo(file: FsFile): Boolean = MediaFiles.isVideo(file.name)

    /** Trailers (`<name>-trailer.mkv`, the Kodi convention) and release samples are no movies. */
    private fun isExtra(file: FsFile): Boolean {
        val stem = file.nameWithoutExtension.lowercase()
        return stem.endsWith("-trailer") || stem == "sample" || stem.endsWith("-sample") || stem.endsWith(".sample")
    }

    /**
     * A folder is a show when it says so (`tvshow.nfo`), keeps `Season NN`
     * subfolders, every one of its videos is episode-named (`SxxExx`), or its videos
     * agree on a numbering ([numbering]: `Show 101 - Title`, `sr.01.title`). The
     * last rules are deliberately all-or-nothing: an `Incoming` dump that mixes
     * episodes with `Title (Year)` movies is a pile of loose files, not a show.
     */
    private fun isShowDirectory(files: List<FsFile>, subDirs: List<FsFile>): Boolean {
        if (files.any { it.name.equals("tvshow.nfo", ignoreCase = true) }) return true
        if (subDirs.any { seasonDirName.matches(it.name) }) return true
        val videos = files.filter { isVideo(it) }
        if (videos.isEmpty()) return false
        return videos.all { episodeRefFromName(it.name) != null || bareEpisodeFromName(it.name) != null } ||
            numbering(videos) != null
    }

    /**
     * The episodes a folder's videos carry as a numbering of their own — see [numberedEpisodes] —
     * unless they are the parts of one multi-part movie (`Heat cd01`, `Heat cd02`).
     */
    private fun numbering(videos: List<FsFile>, defaultSeason: Int = 1): Map<String, NumberedEpisode>? {
        val names = videos.filter { !isExtra(it) }.map { it.name }
        if (MovieStacking.stack(names).singleOrNull()?.parts?.size == names.size) return null
        return numberedEpisodes(names, defaultSeason)
    }

    /**
     * A folder is ONE movie when it carries a `movie.nfo`, holds a single video that
     * is no episode, or holds the parts of one multi-part movie. A folder with several
     * unrelated videos (an `Incoming` dump) is not one movie — each video is handled on its own.
     */
    private fun isMovieDirectory(files: List<FsFile>): Boolean {
        if (files.any { it.name.equals("movie.nfo", ignoreCase = true) }) return true
        val videos = files.filter { isVideo(it) && !isExtra(it) }
        if (videos.size > 1) {
            // A multi-part movie: every video belongs to one stack.
            return MovieStacking.stack(videos.map { it.name }).singleOrNull()?.parts?.size == videos.size
        }
        // One video that is no episode: the folder is that movie.
        val video = videos.singleOrNull() ?: return false
        return episodeRefFromName(video.name) == null && bareEpisodeFromName(video.name) == null
    }

    /** The intro and credits the `<video>.edl` beside [video] marks; nothing when there is none. */
    private fun edlSkips(video: FsFile, names: List<String>): EdlSkips {
        val edl = EditDecisionList.fileNameFor(video.name)
        val hit = names.firstOrNull { it.equals(edl, ignoreCase = true) } ?: return EdlSkips(null, null)
        val text = video.folder.child(hit).readTextSafe() ?: return EdlSkips(null, null)
        return EditDecisionList.skips(EditDecisionList.parse(text))
    }

    private fun sidecarNfo(video: FsFile, names: List<String>): FsFile? {
        val nfo = video.nameWithoutExtension + ".nfo"
        val hit = names.firstOrNull { it.equals(nfo, ignoreCase = true) } ?: return null
        return video.folder.child(hit)
    }

    // ----- shows ---------------------------------------------------------------------------------

    private fun parseShow(dir: FsFile, files: List<FsFile>, subDirs: List<FsFile>): Show? {
        val nfoFile = files.firstOrNull { it.name.equals("tvshow.nfo", ignoreCase = true) }
        val info = nfoFile?.readTextSafe()?.let { runCatching { parseShowNfo(it) }.getOrNull() }

        // When the loose files all name the same show, that name beats the
        // folder's — a dump folder called `Incoming` full of `Firefly.SxxExx`
        // files is Firefly, not a show named Incoming.
        val looseKey = files.filter { isVideo(it) }
            .mapNotNull { showKeyFromName(it.nameWithoutExtension) }
            .distinct()
            .singleOrNull()

        val folderName = ReleaseName.parse(dir.name)
        val title = info?.title ?: looseKey ?: folderName.title
        val year = info?.firstAiredYear ?: folderName.year
        val showNames = files.map { it.name }

        // Seasons from `Season NN` subfolders…
        val fromDirs = subDirs.mapNotNull { sub ->
            val number = seasonDirName.find(sub.name)?.groupValues?.get(1)?.toIntOrNull()
                ?: sub.name.filter { it.isDigit() }.toIntOrNull()
                ?: return@mapNotNull null
            val siblings = sub.listFiles()?.map { it.name } ?: return@mapNotNull null
            val videos = sub.listFiles()!!.filter { isVideo(it) }
            val numbered = numbering(videos, defaultSeason = number)
            val episodes = videos
                .mapNotNull { video -> parseEpisode(video, siblings, seasonFolder = number, numbered?.get(video.name)) }
                .sortedBy { it.number }
            val poster = findArt(siblings)[ArtKind.Poster]?.let { sub.child(it).path }
                ?: seasonPoster(dir, showNames, number)
            val plot = siblings.firstOrNull { it.equals("season.nfo", ignoreCase = true) }
                ?.let { sub.child(it).readTextSafe() }
                ?.let { runCatching { parseSeasonNfo(it) }.getOrNull()?.plot }
            if (episodes.isEmpty()) null else Season(number, episodes, poster, plot)
        }
        // …and virtual seasons from episode-named files sitting loose in the show
        // folder itself: `s02e01.mkv` belongs to season 2 whether or not a folder says so,
        // and absolute numbering (`EP002.mkv`, no seasons at all) is season 1.
        val looseVideos = files.filter { isVideo(it) }
        val numbered = numbering(looseVideos)
        val fromLoose = looseVideos
            .mapNotNull { video ->
                val number = numbered?.get(video.name)
                parseEpisode(video, files.map { f -> f.name }, seasonFolder = 1, number)
                    ?.let { (refSeason(video) ?: number?.ref?.season) to it }
            }
            .groupBy({ it.first }, { it.second })
            .mapNotNull { (number, episodes) ->
                number?.let { Season(it, episodes.sortedBy { e -> e.number }, seasonPoster(dir, showNames, it)) }
            }

        val seasons = (fromDirs + fromLoose)
            .groupBy { it.number }
            .map { (number, list) ->
                val episodes = list.flatMap { it.episodes }.sortedBy { it.number }
                Season(number, episodes, list.firstNotNullOfOrNull { it.posterPath }, list.firstNotNullOfOrNull { it.plot })
            }
            .sortedBy { it.number }

        val art = findArt(files.map { it.name })
        return Show(
            title = title,
            year = year,
            genres = info?.genres ?: emptyList(),
            path = dir.path,
            posterPath = art[ArtKind.Poster]?.let { dir.child(it).path },
            minAge = minAgeOf(info?.mpaa),
            fanartPath = art[ArtKind.Fanart]?.let { dir.child(it).path },
            plot = info?.plot,
            seasons = seasons,
            rating = info?.rating,
            studios = info?.studios ?: emptyList(),
            premiered = info?.premiered,
            cast = info?.cast?.map { it.name } ?: emptyList(),
        )
    }

    /**
     * One episode file. [seasonFolder] is the season of the `Season NN` folder it sits in, which
     * lets a bare `E02 - Title.mkv` count as an episode of that season; [numbered] is what the
     * folder's own numbering says of it.
     */
    private fun parseEpisode(
        video: FsFile,
        siblingNames: List<String>,
        seasonFolder: Int? = null,
        numbered: NumberedEpisode? = null,
    ): Episode? {
        val nfo = sidecarNfo(video, siblingNames)?.readTextSafe()
            ?.let { runCatching { parseEpisodeNfo(it) }.getOrNull() }
        val ref: EpisodeRef? = episodeRefFromName(video.name)
            ?: seasonFolder?.let { season -> bareEpisodeFromName(video.name)?.let { EpisodeRef(season, it) } }
            ?: numbered?.ref
        if (nfo?.episode == null && ref == null) return null

        val skips = edlSkips(video, siblingNames)
        val stem = video.nameWithoutExtension
        val thumb = siblingNames.firstOrNull {
            it.substringBeforeLast('.').equals("$stem-thumb", ignoreCase = true) && ImageFormats.isImage(it)
        }

        return Episode(
            number = nfo?.episode ?: ref!!.episode,
            title = nfo?.title ?: ReleaseName.episodeTitle(stem) ?: numbered?.title,
            firstAired = nfo?.firstAired,
            plot = nfo?.plot ?: nfo?.outline,
            watched = (nfo?.playcount ?: 0) > 0,
            videoPath = video.path,
            thumbPath = thumb?.let { video.folder.child(it).path },
            intro = skips.intro,
            credits = skips.credits,
            audioLanguages = nfo?.audioLanguages ?: emptyList(),
            subtitleLanguages = nfo?.subtitleLanguages ?: emptyList(),
            quality = Quality.of(nfo?.streamDetails),
            addedMs = nfo?.dateAddedMs ?: video.addedTime(),
        )
    }

    /** `seasonNN-poster.jpg` beside the show (`season-specials-poster` for season 0), the Kodi way. */
    private fun seasonPoster(showDir: FsFile, showNames: List<String>, season: Int): String? {
        val base = if (season == 0) "season-specials-poster" else "season%02d-poster".format(season)
        return showNames.firstOrNull { name ->
            name.substringBeforeLast('.').equals(base, ignoreCase = true) &&
                ImageFormats.isImage(name)
        }?.let { showDir.child(it).path }
    }

    /** A poster named after the video: `<stem>-poster.jpg` first, then a plain `<stem>.jpg`. */
    private fun stemPoster(stem: String, names: List<String>): String? {
        val lower = stem.lowercase()
        fun image(name: String) = ImageFormats.isImage(name)
        return names.firstOrNull { it.lowercase().startsWith("$lower-poster.") && image(it) }
            ?: names.firstOrNull { it.substringBeforeLast('.').lowercase() == lower && image(it) }
    }

    // ----- movies --------------------------------------------------------------------------------

    /**
     * A ripped disc's folder as one movie, played by the folder's location: named by its NFO — `movie.nfo` beside
     * the disc, or Kodi's `VIDEO_TS/VIDEO_TS.nfo` or `BDMV/index.nfo` inside it — else by the folder's name, with the
     * folder's art.
     */
    private fun parseDiscFolder(dir: FsFile, files: List<FsFile>, structure: List<FsFile>): Movie {
        val names = files.map { it.name }
        val inner = structure.flatMap { it.listFiles().orEmpty() }
        val nfoFile = files.firstOrNull { it.name.equals("movie.nfo", ignoreCase = true) }
            ?: inner.firstOrNull { it.name.equals("VIDEO_TS.nfo", ignoreCase = true) }
            ?: inner.firstOrNull { it.name.equals("index.nfo", ignoreCase = true) }
        val info = nfoFile?.readTextSafe()?.let { runCatching { parseMovieNfo(it) }.getOrNull() }
        val name = ReleaseName.parse(dir.name)
        val art = findArt(names)
        // The disc's size is that of its videos: DVD's VOBs, Blu-ray's STREAM folder.
        val streams = inner.firstOrNull { it.isDirectory && it.name.equals("STREAM", ignoreCase = true) }
            ?.listFiles().orEmpty()
        val size = (inner.filter { it.isFile } + streams).sumOf { it.length() }
        return Movie(
            title = info?.title ?: name.title,
            year = info?.year ?: name.year,
            genres = info?.genres ?: emptyList(),
            path = dir.path,
            posterPath = art[ArtKind.Poster]?.let { dir.child(it).path },
            minAge = minAgeOf(info?.mpaa),
            fanartPath = art[ArtKind.Fanart]?.let { dir.child(it).path },
            videoPath = dir.path,
            plot = info?.plot,
            runtimeMinutes = info?.runtimeMinutes,
            cast = info?.cast?.map { it.name } ?: emptyList(),
            playcount = info?.playcount ?: 0,
            audioLanguages = info?.audioLanguages ?: emptyList(),
            subtitleLanguages = info?.subtitleLanguages ?: emptyList(),
            quality = Quality.of(info?.streamDetails),
            rating = info?.rating,
            addedMs = info?.dateAddedMs ?: dir.addedTime(),
            directors = info?.directors ?: emptyList(),
            studios = info?.studios ?: emptyList(),
            premiered = info?.premiered,
            trailerPath = trailerOf(dir.name, files, wholeFolder = true),
            sizeBytes = size.takeIf { it > 0 },
        )
    }

    private fun parseMovieFolder(dir: FsFile, files: List<FsFile>): Movie? {
        val videos = files.filter { isVideo(it) && !isExtra(it) }
        val stack = MovieStacking.stack(videos.map { it.name }).firstOrNull()
        val parts = stack?.parts?.map { name -> videos.first { it.name == name } }
            ?: listOfNotNull(videos.maxByOrNull { it.length() })
        val video = parts.firstOrNull() ?: return null
        val names = files.map { it.name }

        val nfoFile = files.firstOrNull { it.name.equals("movie.nfo", ignoreCase = true) }
            ?: sidecarNfo(video, names)
        val info = nfoFile?.readTextSafe()?.let { runCatching { parseMovieNfo(it) }.getOrNull() }

        // The folder names the movie; the file only when the folder carries no year but the file does.
        val folderName = ReleaseName.parse(dir.name)
        val videoName = ReleaseName.parse(stack?.title ?: video.nameWithoutExtension)
        val name = if (folderName.year == null && videoName.year != null) videoName else folderName

        val stem = stack?.title ?: video.nameWithoutExtension
        val art = findArt(names)
        val poster = stemPoster(stem, names) ?: art[ArtKind.Poster]
        val fanart = names.firstOrNull { it.lowercase().startsWith("${stem.lowercase()}-fanart.") }
            ?: art[ArtKind.Fanart]
        return Movie(
            title = info?.title ?: containerTitle(video) ?: name.title,
            year = info?.year ?: name.year ?: folderName.year ?: videoName.year,
            genres = info?.genres ?: emptyList(),
            path = dir.path,
            posterPath = poster?.let { dir.child(it).path },
            minAge = minAgeOf(info?.mpaa),
            fanartPath = fanart?.let { dir.child(it).path },
            videoPath = video.path,
            plot = info?.plot,
            runtimeMinutes = info?.runtimeMinutes,
            cast = info?.cast?.map { it.name } ?: emptyList(),
            playcount = info?.playcount ?: 0,
            intro = edlSkips(parts.first(), names).intro,
            credits = edlSkips(parts.last(), names).credits,
            parts = parts.map { it.path },
            audioLanguages = info?.audioLanguages ?: emptyList(),
            subtitleLanguages = info?.subtitleLanguages ?: emptyList(),
            quality = Quality.of(info?.streamDetails),
            rating = info?.rating,
            addedMs = info?.dateAddedMs ?: video.addedTime(),
            directors = info?.directors ?: emptyList(),
            studios = info?.studios ?: emptyList(),
            premiered = info?.premiered,
            trailerPath = trailerOf(stem, files, wholeFolder = true),
            sizeBytes = parts.sumOf { it.length() },
        )
    }

    private fun parseLooseMovie(
        video: FsFile,
        siblings: List<FsFile>,
        parts: List<FsFile> = listOf(video),
        stackTitle: String? = null,
    ): Movie? {
        val names = siblings.map { it.name }
        val info = sidecarNfo(video, names)?.readTextSafe()
            ?.let { runCatching { parseMovieNfo(it) }.getOrNull() }
        val name = ReleaseName.parse(stackTitle ?: video.nameWithoutExtension)

        // Per-movie art beside a loose file: `Coco (2017)-poster.jpg` or `Coco (2017).jpg`.
        val stem = stackTitle ?: video.nameWithoutExtension
        val poster = stemPoster(stem, names)
        val fanart = names.firstOrNull { it.lowercase().startsWith("${stem.lowercase()}-fanart.") }

        return Movie(
            title = info?.title ?: containerTitle(video) ?: name.title,
            year = info?.year ?: name.year,
            genres = info?.genres ?: emptyList(),
            path = video.folder.path,
            posterPath = poster?.let { video.folder.child(it).path },
            minAge = minAgeOf(info?.mpaa),
            fanartPath = fanart?.let { video.folder.child(it).path },
            videoPath = video.path,
            plot = info?.plot,
            runtimeMinutes = info?.runtimeMinutes,
            cast = info?.cast?.map { it.name } ?: emptyList(),
            playcount = info?.playcount ?: 0,
            intro = edlSkips(parts.first(), names).intro,
            credits = edlSkips(parts.last(), names).credits,
            parts = parts.map { it.path },
            audioLanguages = info?.audioLanguages ?: emptyList(),
            subtitleLanguages = info?.subtitleLanguages ?: emptyList(),
            quality = Quality.of(info?.streamDetails),
            rating = info?.rating,
            addedMs = info?.dateAddedMs ?: video.addedTime(),
            directors = info?.directors ?: emptyList(),
            studios = info?.studios ?: emptyList(),
            premiered = info?.premiered,
            trailerPath = trailerOf(stem, siblings, wholeFolder = false),
            sizeBytes = parts.sumOf { it.length() },
        )
    }

    /**
     * The trailer for the film named [stem]: `<stem>-trailer.*`, or — in a folder that is one film —
     * any `*-trailer.*` video there.
     */
    private fun trailerOf(stem: String, files: List<FsFile>, wholeFolder: Boolean): String? {
        val trailers = files.filter { isVideo(it) && it.nameWithoutExtension.lowercase().endsWith("-trailer") }
        return (
            trailers.firstOrNull { it.nameWithoutExtension.equals("$stem-trailer", ignoreCase = true) }
                ?: trailers.firstOrNull()?.takeIf { wholeFolder }
            )?.path
    }

    /** The file's modification time, which is when it was copied in for most libraries; null when unknown. */
    private fun FsFile.addedTime(): Long? = lastModified().takeIf { it > 0 }

    /**
     * The title stored inside the video file, for movies without an NFO title. One written like a release
     * name (`Coco.2017.1080p.x264-GRP`, no spaces) gets the same clean-up as a file name.
     */
    private fun containerTitle(video: FsFile): String? {
        val raw = ContainerTitle.read(video) ?: return null
        return if (' ' in raw) raw else ReleaseName.parse(raw).title.ifEmpty { null }
    }

    /** The season a loose file in a show folder belongs to; a bare `EP002` (absolute numbering) is season 1. */
    private fun refSeason(video: FsFile): Int? =
        episodeRefFromName(video.name)?.season ?: bareEpisodeFromName(video.name)?.let { 1 }

    private fun FsFile.readTextSafe(): String? = readTextOrNull()

    /** The folder a file lies in; itself at a source's root, which never holds a video. */
    private val FsFile.folder: FsFile get() = parentFile ?: this
}
