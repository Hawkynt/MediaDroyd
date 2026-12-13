package com.hawkynt.mediadroyd.ui

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.hawkynt.mediadroyd.player.AndroidPlaybackEngine
import com.hawkynt.mediadroyd.player.PlayerPanel

/**
 * The external display a video can be sent to — HDMI, a USB-C dock, a wireless display — or null.
 * With [casting], follows the display streaming to a Chromecast instead.
 */
@Composable
fun rememberExternalDisplay(casting: Boolean = false): Display? {
    val context = LocalContext.current
    val displays = remember { context.getSystemService(DisplayManager::class.java) }
    var display by remember(casting) { mutableStateOf(displays.presentationDisplay(casting)) }
    DisposableEffect(displays, casting) {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) { display = displays.presentationDisplay(casting) }
            override fun onDisplayRemoved(displayId: Int) { display = displays.presentationDisplay(casting) }
            override fun onDisplayChanged(displayId: Int) { display = displays.presentationDisplay(casting) }
        }
        displays.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        onDispose { displays.unregisterDisplayListener(listener) }
    }
    return display
}

private fun DisplayManager.presentationDisplay(casting: Boolean): Display? =
    getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        .firstOrNull { it.name.startsWith(com.hawkynt.mediadroyd.player.CastPictureEncoder.DISPLAY_PREFIX) == casting }

/** Google Home's 1080p Cast presentation is exposed as 60 Hz while its encoder samples at 30000/1001 fps. */
internal val Display.castStreamLimitHz: Float?
    get() = mode.let {
        if (name == "Cast Receiver" && it.physicalWidth == 1920 && it.physicalHeight == 1080 && it.refreshRate == 60f) {
            30_000f / 1001
        } else {
            null
        }
    }

/**
 * The video alone, full screen on [display]; the phone keeps the controls. Uses the same player
 * panel as the phone, so fit, zoom and picture correction apply there as well.
 */
class VideoPresentation(
    context: Context,
    display: Display,
    private val engine: AndroidPlaybackEngine,
    private val steady: Boolean = false,
) : Presentation(context, display) {

    lateinit var playerView: PlayerPanel
        private set

    private var released = false

    /** Called when the system takes the presentation down by itself — its display changed or went — not [release]. */
    var onLost: (() -> Unit)? = null

    init {
        setOnDismissListener { if (!released) onLost?.invoke() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playerView = PlayerPanel.inflate(context, controls = false).apply { show(engine) }
        if (steady) {
            // An encoder fed by this display gets a picture only when something on it changes; a paused film changes
            // nothing. One corner pixel, black or all but black in turn, keeps the pictures coming.
            val tick = android.view.View(context).apply { setBackgroundColor(Color.BLACK) }
            setContentView(android.widget.FrameLayout(context).apply {
                addView(playerView.root)
                addView(tick, android.widget.FrameLayout.LayoutParams(1, 1))
            })
            var lit = false
            val step = object : Runnable {
                override fun run() {
                    if (released) return
                    lit = !lit
                    tick.setBackgroundColor(if (lit) NEAR_BLACK else Color.BLACK)
                    tick.postDelayed(this, TICK_MS)
                }
            }
            tick.post(step)
        } else {
            setContentView(playerView.root)
        }
        // What the picture leaves free is black, whatever colour the window's theme would give it.
        playerView.root.setBackgroundColor(Color.BLACK)
        window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
    }

    private companion object {
        const val TICK_MS = 50L
        const val NEAR_BLACK = 0xFF010101.toInt()
    }

    /** Hands the picture back: the player stops drawing here before the window goes. */
    fun release() {
        released = true
        if (::playerView.isInitialized) playerView.show(null)
        dismiss()
    }
}
