package com.hawkynt.mediadroyd.cast

import kotlin.math.abs

/**
 * The AAC encoder's lead-in: how many samples late its output decodes, against the sound it was given. An AAC
 * encoder starts with priming samples it does not announce here (the stream carries no edit list), so every decoder
 * — the Chromecast's included — plays its sound that much late. It differs from encoder to encoder, so it is
 * measured on the device: a [click] in silence is sent through the encoder and a decoder, and [of] finds it again.
 */
object AacLeadIn {
    /** Samples per channel sent through: ten AAC frames. */
    const val FRAMES = 10 * 1024

    /** Where the click sits: a few frames in, with room after it for the longest lead-in looked for. */
    const val CLICK_AT = 2 * 1024

    /** The longest lead-in believed: five frames. */
    const val MAX_SAMPLES = 5 * 1024

    private const val CLICK: Short = 20_000

    /** What a decoder hands back quieter than this is the codec's noise, not the click. */
    private const val HEARD = 2_000

    /** 16-bit interleaved PCM of [channels] channels: silence with one loud sample at [CLICK_AT] in each channel. */
    fun click(channels: Int): ShortArray = ShortArray(FRAMES * channels).also { pcm ->
        repeat(channels) { pcm[CLICK_AT * channels + it] = CLICK }
    }

    /**
     * The lead-in in samples, from the [decoded] 16-bit interleaved PCM of [channels] channels that came back for the
     * [click]: where its loudest sample sits, less where it was sent. Null for no click heard, or one heard early.
     */
    fun of(decoded: ShortArray, channels: Int): Int? {
        var loudest = -1
        var level = HEARD
        for (index in decoded.indices) {
            val value = abs(decoded[index].toInt())
            if (value > level) {
                level = value
                loudest = index / channels
            }
        }
        return (loudest - CLICK_AT).takeIf { loudest >= 0 && it in 0..MAX_SAMPLES }
    }

    /** [samples] in microseconds at [sampleRate]. */
    fun micros(samples: Int, sampleRate: Int): Long = (samples * 1_000_000L + sampleRate / 2) / sampleRate
}
