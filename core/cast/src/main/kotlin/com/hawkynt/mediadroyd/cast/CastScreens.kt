package com.hawkynt.mediadroyd.cast

/**
 * Which screen is which while a video plays elsewhere: the app's own private display the rendered cast encodes
 * ([renderedName]), or a screen the phone mirrors to (Smart View, Google Home's screen cast, HDMI). Everything the
 * rendered cast changes about playback is tied to its own display, so mirrored playback never gets any of it.
 */
object CastScreens {
    private const val RENDERED_PREFIX = "MediaDroyd Cast: "

    /** The name of the private display the rendered cast to [receiver] encodes. */
    fun renderedName(receiver: String) = RENDERED_PREFIX + receiver

    /** Whether the display named [name] is the rendered cast's own. */
    fun isRendered(name: String) = name.startsWith(RENDERED_PREFIX)

    /** Which of the presentation displays [names] gets the picture: the cast's own while [casting], else a mirror. */
    fun pick(names: List<String>, casting: Boolean): Int? =
        names.indexOfFirst { isRendered(it) == casting }.takeIf { it >= 0 }

    /** Google Home's 1080p screen cast says 60 Hz while its encoder samples at 30000/1001 fps; others say true. */
    fun mirrorStreamLimitHz(name: String, width: Int, height: Int, refreshHz: Float): Float? =
        if (name == "Cast Receiver" && width == 1920 && height == 1080 && refreshHz == 60f) 30_000f / 1001 else null

    /** Whether the display needs a picture that never stands still: only the cast's encoder stops on a still one. */
    fun keepFramesComing(name: String) = isRendered(name)
}
