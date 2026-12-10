package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.LocalFile
import java.io.File
import java.io.InputStream

/**
 * Ripped discs as one film each: a folder holding `VIDEO_TS` (DVD-Video) or `BDMV` (Blu-ray) — or being one —, or a
 * disc image (`.iso`) holding either. Its main title is the longest one ([mainTitle]): the film, not the trailers,
 * extras or menu loops. It plays as one stream of bytes ([DiscTitleFile]) — no menus —, its chapters, sound and
 * subtitle streams named by the disc's own tables.
 *
 * The library keeps a disc under its folder's or image's location; everything that reads a video by its location —
 * the player on both platforms, the chapters — asks [resolve] first.
 */
object DiscTitles {

    private const val DVD_FOLDER = "VIDEO_TS"
    private const val BLU_RAY_FOLDER = "BDMV"
    private const val KEPT = 8

    private val opened = object : LinkedHashMap<String, DiscTitle?>(KEPT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DiscTitle?>) = size > KEPT
    }

    /** Whether a folder whose entries are [names] is a ripped disc: it holds `VIDEO_TS` or `BDMV`. */
    fun isDiscFolder(names: Collection<String>): Boolean =
        names.any { it.equals(DVD_FOLDER, ignoreCase = true) || it.equals(BLU_RAY_FOLDER, ignoreCase = true) }

    /** Whether [name] is a folder no film is looked for in: a disc's own structure (`VIDEO_TS`, `BDMV`, …). */
    fun isDiscStructure(name: String): Boolean =
        name.uppercase() in setOf(DVD_FOLDER, BLU_RAY_FOLDER, "AUDIO_TS", "CERTIFICATE")

    /** Whether [name] is a disc image by its extension (`.iso`). */
    fun isImage(name: String): Boolean = DiscImage.isImage(name)

    /**
     * The main title of the disc at [location] — a disc folder, its `VIDEO_TS` or `BDMV`, or an image —, remembered
     * for the last few discs asked for; null when it is none or holds no playable title.
     */
    fun mainTitle(location: FsFile): DiscTitle? {
        val key = location.path
        synchronized(opened) { if (opened.containsKey(key)) return opened[key] }
        val title = runCatching { mainTitle(titles(location)) }.getOrNull()
        synchronized(opened) { opened[key] = title }
        return title
    }

    /** Every title of the disc at [location]; empty when it is no disc. */
    fun titles(location: FsFile): List<DiscTitle> {
        val root = if (location.isFile && isImage(location.name)) DiscImage.open(location) ?: return emptyList()
        else location
        val name = root.name.uppercase()
        if (name == DVD_FOLDER) return DvdVideo.titles(root)
        if (name == BLU_RAY_FOLDER) return BluRay.titles(root)
        val children = root.listFiles() ?: return emptyList()
        children.firstOrNull { it.isDirectory && it.name.equals(BLU_RAY_FOLDER, ignoreCase = true) }
            ?.let { bdmv -> BluRay.titles(bdmv).takeIf { it.isNotEmpty() }?.let { return it } }
        return children.firstOrNull { it.isDirectory && it.name.equals(DVD_FOLDER, ignoreCase = true) }
            ?.let(DvdVideo::titles)
            .orEmpty()
    }

    /**
     * The film among [titles]: the longest, as players without menus pick it; of equally long ones the one with more
     * chapters, then the first.
     */
    fun mainTitle(titles: List<DiscTitle>): DiscTitle? = titles
        .filter { it.durationMs > 0 && it.segments.isNotEmpty() }
        .sortedWith(compareByDescending<DiscTitle> { it.durationMs }.thenByDescending { it.chapters.size })
        .firstOrNull()

    /** The main title of the disc at [location] as one file to read; null when it is no disc. */
    fun file(location: FsFile): DiscTitleFile? = mainTitle(location)?.let { DiscTitleFile(location, it) }

    /**
     * Whether [location] may be a disc, by its look alone: an image by its name, or a folder (which [file] then looks
     * into). A path on this device is checked on it; anything else counts only by its name.
     */
    fun mayBeDisc(location: String): Boolean {
        val name = location.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        if (isImage(name)) return true
        val local = File(location)
        return local.isAbsolute && local.isDirectory
    }

    /**
     * [files] — what a stored location resolves to on its source — with discs turned into their main title: the
     * player and everything else that reads a video by its location ask this. A location on this device that is no
     * disc resolves as [files] has it.
     */
    fun resolve(location: String, files: (String) -> FsFile?): FsFile? {
        if (!mayBeDiscLocation(location)) return files(location)
        val local = File(location)
        val target = if (local.isAbsolute) LocalFile(local) else files(location) ?: return null
        return file(target) ?: if (local.isAbsolute) files(location) else target
    }

    /**
     * [mayBeDisc], with a network location counted too where its name has no video's extension: a folder there is
     * only seen by asking its source.
     */
    fun mayBeDiscLocation(location: String): Boolean =
        mayBeDisc(location) || (!File(location).isAbsolute && location.substringAfterLast('/').substringAfterLast('.',
            "").let { it.isEmpty() || it.length > 4 || ' ' in it })
}

/**
 * A disc's [title] read as one file: its segments end to end. Its name and path are the disc's own ([disc]), the key
 * its watched mark and resume point are kept under.
 */
class DiscTitleFile(val disc: FsFile, val title: DiscTitle) : FsFile {
    override val name: String get() = disc.name
    override val path: String get() = disc.path
    override val isDirectory: Boolean get() = false
    override val parentFile: FsFile? get() = disc.parentFile

    override fun length(): Long = title.length

    override fun lastModified(): Long = disc.lastModified()

    override fun listFiles(): List<FsFile>? = null

    override fun child(name: String): FsFile = disc.child(name)

    override fun open(offset: Long): InputStream = SegmentStream(title.segments, offset)

    override fun toString(): String = path
}
