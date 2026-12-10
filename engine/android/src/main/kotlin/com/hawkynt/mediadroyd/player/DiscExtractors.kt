package com.hawkynt.mediadroyd.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.SubtitleTranscodingExtractor
import com.hawkynt.mediadroyd.library.FsFile
import com.hawkynt.mediadroyd.library.disc.DiscKind
import com.hawkynt.mediadroyd.library.disc.DiscTitleFile
import com.hawkynt.mediadroyd.library.disc.DiscTitles

/**
 * The extractor for a ripped disc's main title (disc.DiscTitles), which plays as one stream from the disc's own
 * location: a DVD's program stream through [DvdExtractor], a Blu-ray's transport stream through FFmpeg's demuxer
 * ([FfmpegExtractor]), which reads every codec a Blu-ray carries. Either way the subtitles are parsed by [parsers] as
 * Media3 parses them while reading.
 */
@OptIn(UnstableApi::class)
object DiscExtractors {

    /** The disc title at [uri], read through [files]; null when it is no disc. */
    fun titleOf(uri: Uri, files: (String) -> FsFile?): DiscTitleFile? {
        val location = locationOf(uri)
        if (!DiscTitles.mayBeDiscLocation(location)) return null
        return runCatching { files(location) as? DiscTitleFile }.getOrNull()
    }

    /** The extractor for the disc at [uri]; null when it is no disc, so the usual ones read it. */
    fun of(uri: Uri, files: (String) -> FsFile?, parsers: SubtitleParser.Factory): Extractor? {
        val disc = titleOf(uri, files) ?: return null
        val inner = when (disc.title.kind) {
            DiscKind.DVD -> DvdExtractor(disc.title)
            DiscKind.BLU_RAY -> FfmpegExtractor(uri, files, disc)
        }
        return SubtitleTranscodingExtractor(inner, parsers)
    }
}
