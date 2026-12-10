package com.hawkynt.mediadroyd.library

import com.hawkynt.mediadroyd.library.disc.DiscTitleFile
import com.hawkynt.mediadroyd.library.disc.DiscTitles
import java.io.File

/**
 * The chapters of any video, read by its content: Matroska / WebM ([MatroskaChapters]), MP4 / QuickTime
 * ([Mp4Chapters]) and Ogg ([OggChapters]). MPEG program and transport streams and AVI carry no chapter
 * titles, so they have none; their intros and credits come from an edit decision list instead. A ripped disc — its
 * folder or image — has its main title's chapters, from the disc's own tables ([DiscTitles]).
 */
object Chapters {

    private val EBML_MAGIC = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())

    fun read(file: File): List<Chapter> = read(LocalFile(file))

    /** The chapters of a video on any source. */
    fun read(file: FsFile): List<Chapter> {
        if (file is DiscTitleFile) return file.title.chapters
        if (file.isDirectory || DiscTitles.isImage(file.name)) {
            DiscTitles.mainTitle(file)?.let { return it.chapters }
            if (file.isDirectory) return emptyList()
        }
        val head = runCatching { file.open().use { it.readNBytes(12) } }.getOrNull() ?: return emptyList()
        return when {
            head.size >= 4 && head.copyOf(4).contentEquals(EBML_MAGIC) -> MatroskaChapters.parse(file)
            OggChapters.accepts(head) -> OggChapters.parse(file)
            Mp4Chapters.accepts(head) -> Mp4Chapters.parse(file)
            else -> emptyList()
        }
    }
}
