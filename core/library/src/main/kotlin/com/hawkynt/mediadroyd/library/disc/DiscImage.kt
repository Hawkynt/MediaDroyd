package com.hawkynt.mediadroyd.library.disc

import com.hawkynt.mediadroyd.library.BlockReader
import com.hawkynt.mediadroyd.library.FsFile
import java.io.InputStream

/**
 * A disc image (`.iso`) read as folders and files: its UDF file system ([Udf]) where it has one — every DVD-Video and
 * Blu-ray image does —, else ISO 9660 with Joliet's names ([Iso9660]). Nothing is unpacked: a file inside is the list
 * of the image's byte runs it occupies, read from the image as they are reached.
 */
object DiscImage {

    /** The image's root folder, or null when [image] holds neither UDF nor ISO 9660. */
    fun open(image: FsFile): FsFile? = runCatching {
        Sectors(image).use { sectors ->
            val root = Udf.read(sectors) ?: Iso9660.read(sectors) ?: return@runCatching null
            ImageFile(image, root, null, "")
        }
    }.getOrNull()

    /** Whether [name] is a disc image by its extension. */
    fun isImage(name: String): Boolean = name.substringAfterLast('.', "").equals("iso", ignoreCase = true)

    /**
     * An entry as a file system lists it: a folder with its [children], or a file of [length] bytes in [extents]. The
     * whole tree is read when the image is opened — a disc holds tens of files, a few hundred at most.
     */
    internal class Entry(
        val name: String,
        val isDirectory: Boolean,
        val length: Long,
        val extents: List<Segment>,
        val modifiedMs: Long,
        val children: List<Entry> = emptyList(),
    )

    /** 2048-byte sectors of an image, read through a [BlockReader] so directory walks stay in memory. */
    internal class Sectors(val image: FsFile) : AutoCloseable {
        private val reader = BlockReader(image, BLOCK, KEPT)

        /** The number of whole sectors in the image; 0 when its size is unknown. */
        val count: Long get() = image.length() / SIZE

        fun read(sector: Long, count: Int = 1): ByteArray? = bytes(sector * SIZE, count * SIZE)

        fun bytes(at: Long, length: Int): ByteArray? {
            val out = ByteArray(length)
            var done = 0
            while (done < length) {
                val read = reader.read(at + done, out, done, length - done)
                if (read <= 0) return null
                done += read
            }
            return out
        }

        override fun close() = reader.close()

        companion object {
            const val SIZE = 2048
            private const val BLOCK = 64 * 1024
            private const val KEPT = 64
        }
    }

    /** One entry of an image as an [FsFile]: listing and reading go to the image; nothing is written. */
    private class ImageFile(
        private val image: FsFile,
        private val entry: Entry,
        private val parent: ImageFile?,
        private val inner: String,
    ) : FsFile {
        override val name: String get() = if (parent == null) image.name else entry.name
        override val path: String get() = if (parent == null) image.path else "${image.path}/$inner"
        override val isDirectory: Boolean get() = entry.isDirectory
        override val parentFile: FsFile? get() = parent ?: image.parentFile

        override fun length(): Long = if (entry.isDirectory) 0 else entry.length

        override fun lastModified(): Long = entry.modifiedMs.takeIf { it > 0 } ?: image.lastModified()

        override fun listFiles(): List<FsFile>? = if (!entry.isDirectory) {
            null
        } else {
            entry.children.map { ImageFile(image, it, this, childPath(it.name)) }
        }

        override fun child(name: String): FsFile {
            val found = entry.children.firstOrNull { it.name == name }
                ?: entry.children.firstOrNull { it.name.equals(name, ignoreCase = true) }
                ?: Entry(name, false, 0, emptyList(), 0)
            return ImageFile(image, found, this, childPath(found.name))
        }

        override fun open(offset: Long): InputStream {
            require(!entry.isDirectory) { "$path is a folder" }
            return SegmentStream(entry.extents, offset)
        }

        private fun childPath(child: String) = if (inner.isEmpty()) child else "$inner/$child"

        override fun equals(other: Any?): Boolean = other is ImageFile && other.path == path

        override fun hashCode(): Int = path.hashCode()

        override fun toString(): String = path
    }
}
