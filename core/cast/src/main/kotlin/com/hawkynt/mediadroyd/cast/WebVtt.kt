package com.hawkynt.mediadroyd.cast

/**
 * A subtitle file beside the video as WebVTT, the one text format the Default Media Receiver shows: SubRip with its
 * times' decimal comma made a full stop (WebVTT, W3C, §4.2 — the cue's times; SubRip's numbers stay as cue
 * identifiers), WebVTT as it is, ASS / SSA as their dialogue lines alone — the times of their Format line's Start and
 * End, the text with its override tags, drawings and comments left out (their looks do not reach the TV).
 */
object WebVtt {

    /** The file [name] holding [text] as WebVTT; null where it is no format this knows. */
    fun from(name: String, text: String): String? {
        val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        return when (name.substringAfterLast('.', "").lowercase()) {
            "vtt" -> if (clean.startsWith("WEBVTT")) clean else "WEBVTT\n\n$clean"
            "srt" -> {
                val cues = clean.trimStart('\n').replace(SRT_TIME) { "${it.groupValues[1]}.${it.groupValues[2]}" }
                "WEBVTT\n\n" + if (cues.endsWith("\n")) cues else "$cues\n"
            }
            "ass", "ssa" -> fromAss(clean)
            else -> null
        }
    }

    private val SRT_TIME = Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})""")
    private val ASS_TAG = Regex("""\{[^}]*}""")
    private val ASS_DRAWING = Regex("""\\p[1-9]""")

    private fun fromAss(text: String): String {
        var inEvents = false
        var fields = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        val cues = ArrayList<Triple<Long, Long, String>>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("[")) {
                inEvents = trimmed.equals("[Events]", ignoreCase = true)
                continue
            }
            if (!inEvents) continue
            if (trimmed.startsWith("Format:", ignoreCase = true)) {
                fields = trimmed.substringAfter(':').split(',').map { it.trim().lowercase() }
                continue
            }
            if (!trimmed.startsWith("Dialogue:", ignoreCase = true)) continue
            val values = trimmed.substringAfter(':').split(',', limit = fields.size).map { it.trim() }
            if (values.size < fields.size) continue
            val raw = values[fields.indexOf("text")]
            if (ASS_DRAWING.containsMatchIn(raw)) continue
            val start = assTime(values[fields.indexOf("start")]) ?: continue
            val end = assTime(values[fields.indexOf("end")]) ?: continue
            val shown = raw.replace(ASS_TAG, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim()
            if (shown.isNotEmpty()) cues += Triple(start, end, shown)
        }
        return buildString {
            append("WEBVTT\n")
            for ((start, end, shown) in cues.sortedBy { it.first }) {
                append("\n${vttTime(start)} --> ${vttTime(end)}\n$shown\n")
            }
        }
    }

    /** An ASS time, `h:mm:ss.cc`, in milliseconds. */
    private fun assTime(t: String): Long? {
        val parts = t.split(':')
        if (parts.size != 3) return null
        val h = parts[0].toLongOrNull() ?: return null
        val m = parts[1].toLongOrNull() ?: return null
        val s = parts[2].toDoubleOrNull() ?: return null
        return (h * 3600 + m * 60) * 1000 + Math.round(s * 1000)
    }

    private fun vttTime(ms: Long) =
        "%02d:%02d:%02d.%03d".format(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
