package com.hawkynt.mediadroyd.cast

/** Output sizes and frame rates within the receiver limits published by Google. */
enum class CastPictureProfile(val width: Int, val height: Int, val fps: Int, val bitRate: Int) {
    FULL_HD(1920, 1080, 60, 8_000_000),
    HD(1280, 720, 60, 5_000_000),
    HD_30(1280, 720, 30, 4_000_000);

    companion object {
        /** Chooses safe H.264 playback limits from the receiver's mDNS model record. */
        fun forModel(model: String?): CastPictureProfile = when (model?.lowercase()) {
            "chromecast ultra", "chromecast with google tv", "google tv streamer" -> FULL_HD
            "chromecast", "google nest hub" -> HD
            else -> HD_30
        }
    }
}
