package com.hawkynt.mediadroyd.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import com.hawkynt.mediadroyd.ui.GearPage
import com.hawkynt.mediadroyd.ui.PlayerCommand
import com.hawkynt.mediadroyd.ui.PlayerPlatform
import com.hawkynt.mediadroyd.ui.PlayerScreen
import com.hawkynt.mediadroyd.ui.PlayerScreenState
import com.hawkynt.mediadroyd.ui.PictureTry
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.ui.input.key.KeyEvent
import com.hawkynt.mediadroyd.ui.playbackFacts
import com.hawkynt.mediadroyd.ui.Playable
import com.hawkynt.mediadroyd.ui.clock
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hawkynt.mediadroyd.engine.MediaRequest
import com.hawkynt.mediadroyd.engine.PlaybackTuning
import com.hawkynt.mediadroyd.engine.Track
import com.hawkynt.mediadroyd.engine.desktop.DesktopPlaybackEngine
import com.hawkynt.mediadroyd.engine.desktop.LiveLogoRemoval
import com.hawkynt.mediadroyd.engine.desktop.MediaReader
import com.hawkynt.mediadroyd.player.AssPicture
import com.hawkynt.mediadroyd.player.AutoCrop
import com.hawkynt.mediadroyd.player.LogoMask
import com.hawkynt.mediadroyd.player.ChromaShift
import com.hawkynt.mediadroyd.player.VhsEdges
import com.hawkynt.mediadroyd.player.PictureAdjustment
import com.hawkynt.mediadroyd.library.FolderDefaults
import com.hawkynt.mediadroyd.player.BurnInDrift
import com.hawkynt.mediadroyd.player.Histogram
import com.hawkynt.mediadroyd.player.PictureCrop
import com.hawkynt.mediadroyd.player.PictureFit
import com.hawkynt.mediadroyd.player.PictureLayout
import com.hawkynt.mediadroyd.player.PicturePlacement
import com.hawkynt.mediadroyd.player.ReadBackDemand
import com.hawkynt.mediadroyd.player.PictureShape
import com.hawkynt.mediadroyd.player.ScreenRect
import com.hawkynt.mediadroyd.player.ScreenWarp
import com.hawkynt.mediadroyd.player.bent
import androidx.compose.ui.draw.drawWithContent
import com.hawkynt.mediadroyd.player.TestPattern
import com.hawkynt.mediadroyd.player.PictureTrial
import com.hawkynt.mediadroyd.player.PlaybackMath
import com.hawkynt.mediadroyd.player.RefreshPeriod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The desktop's player: the shared [PlayerScreen] over the desktop's picture stage — the frame loop that runs each
 * picture through the stage (GlStage) and shows it in this window, or in the stage's own window beneath this one
 * (NativePicture) — its own bottom bar, the window (full screen, the screen kept on), the media keys and the system's
 * now-playing panel, and the rows only the desktop offers: its sound, the histogram, video decoding, this monitor's
 * setup and test patterns.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun DesktopPlayer(
    store: DesktopStore,
    places: DesktopLibrary,
    mediaKeys: MediaKeys,
    queue: List<Playable>,
    startIndex: Int,
    /** The next video starts when one ends: a film's parts always, episodes with binge-watching on. */
    autoAdvance: Boolean,
    fullScreen: Boolean,
    /** More to play once the queue runs out (random movies, #512). */
    more: (() -> List<Playable>)? = null,
    onFullScreen: () -> Unit,
    onExit: () -> Unit,
    screen: () -> OutputScreen = { OutputScreen.Unknown },
    native: NativePicture? = null,
    /** Switches the monitor to the film's rate family where Settings ask for it (Match the refresh rate). */
    refreshMatcher: RefreshMatcher? = null,
) {
    // The sound settings the engine reads as it plays (PlaybackTuning): the household's, kept; night mode for this
    // player only, as on Android.
    var sound by remember { mutableStateOf(store.sound) }
    // Kept for the next video and the next start (#539).
    var nightMode by remember { mutableStateOf(store.state.data.settings.nightMode) }
    var softwareDecoding by remember { mutableStateOf(store.softwareDecoding) }
    val knobs = remember { PlaybackTuning.Mutable() }
    knobs.loudnessDb = sound.loudnessDb
    knobs.normalizeLoudness = sound.evenLoudness
    knobs.audioDelayMs = sound.audioDelayMs
    knobs.equalizerPreampDb = sound.equalizer.preampDb
    knobs.equalizerBandsDb = sound.equalizer.bandsDb
    knobs.nightMode = nightMode
    // The voices raised as Settings say right now (VoiceBoost, #452): Settings can be open beside the playing film.
    // The player's state once made: the subtitle delay with its drift follows the position (SubtitleLook.delayAt).
    val screenState = remember { arrayOfNulls<PlayerScreenState>(1) }
    val tuning = remember {
        object : PlaybackTuning by knobs {
            override val voiceBoostDb get() = store.state.data.settings.voices
            // The desktop cannot tell headphones from speakers: the household says (#453).
            override val headphones
                get() = store.state.data.settings.let { it.headphoneSound && it.headphonesInUse }
            override val subtitleDelayMs get() = screenState[0]?.subtitleDelayNow ?: knobs.subtitleDelayMs
            override val voiceOver get() = screenState[0]?.voiceOver
        }
    }
    val engine = remember {
        DesktopPlaybackEngine(tuning, files = places::playable).apply {
            // MEDIADROYD_MUTE=1: checks and documentation runs play silently.
            if (System.getenv("MEDIADROYD_MUTE") == "1") volume = 0f
            speed = store.speed
            softwareDecoding = store.softwareDecoding
        }
    }
    // The queue, each video's picture and subtitles' look, what is open over the player — as on the phone
    // (PlayerScreenState). MEDIADROYD_SHOW=panel or info: the gear or the info sheet open from the start
    // (documentation and checks).
    val state = remember {
        PlayerScreenState(
            queue, startIndex, store.state, engine, autoAdvance,
            // MEDIADROYD_SHOW=panel, or panel:<page> (playback, picture, sound, subtitles): the gear open from the start.
            panelAtStart = System.getenv("MEDIADROYD_SHOW")?.substringBefore(':') == "panel",
            pageAtStart = System.getenv("MEDIADROYD_SHOW")?.substringAfter("panel:", "")
                ?.let { name -> GearPage.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } }
                ?: GearPage.PLAYBACK,
            infoAtStart = System.getenv("MEDIADROYD_SHOW") == "info",
            more = more,
        )
    }
    screenState[0] = state
    val session = state.session
    val index = session.index
    val playing = session.current
    val subtitleLook = state.subtitleLook
    knobs.subtitleDelayMs = subtitleLook.delayMs
    val bitmap = remember { PictureBitmap() }
    // The picture stage (deinterlacing, upscalers, colour) on the graphics card, made once per player.
    val stage = remember { com.hawkynt.mediadroyd.engine.desktop.GlStage() }
    // Where the picture is shown by the stage itself (NativePicture, Presentation.NATIVE): its window under this
    // screen's see-through one, nothing read back but what a snapshot or the histogram asks for (ReadBackDemand).
    // Null where this window draws the picture read back, as before.
    val pictureWindow = remember { native?.attach(stage) }
    val demand = remember { ReadBackDemand(HISTOGRAM_MS) }
    // Another video opened: the stage's window shows nothing of the last one.
    val openedAnew = remember { BooleanArray(1) }
    // The neural networks, their files in the app-data folder's models/ (DesktopNeural), and what a choice is tried
    // with before it is taken (PictureTrial, as on Android).
    val neural = remember { com.hawkynt.mediadroyd.engine.desktop.DesktopNeural(File(AppFolder.current(), "models")) }
    // Colour is offered where DDColor's files can be had: passed here before, in place, or reachable in the model
    // repository — so its chip appears by itself once they are published.
    val offeredColorizers by androidx.compose.runtime.produceState(
        com.hawkynt.mediadroyd.player.Colorizing.offered(store.colorizerPassed != null),
    ) {
        val ddcolor = com.hawkynt.mediadroyd.player.NeuralModels.DDCOLOR
        val available = withContext(Dispatchers.IO) {
            store.colorizerPassed != null || neural.ready(ddcolor) ||
                com.hawkynt.mediadroyd.player.ModelFolder.reachable(ddcolor)
        }
        value = com.hawkynt.mediadroyd.player.Colorizing.offered(available)
    }
    val trial = remember { DesktopTrial(store, neural) }
    // The mpv user shaders in the folder picked in Settings, else the app-data folder's shaders/ (ShaderFolder), read
    // as the player opens.
    remember { ShaderFolder.load(ShaderFolder.of(store.state.data.settings.shaderFolder, AppFolder.current())) }
    // The picture this video plays with: its own (its shape and colour system with it), else its folder's, else the
    // household's (FolderDefaults), as on the phone — less what a film rendered ahead has baked in (#456).
    val picture = state.shownPicture
    // The setup of the screen the window is on (a lens, a projector).
    var screenSetup by remember { mutableStateOf(store.screenSetup(screen().key)) }
    var canvas by remember { mutableStateOf(IntSize.Zero) }
    val statistics = state.statistics
    // A test pattern shown instead of the video, the video paused meanwhile; null for the video.
    var pattern by remember { mutableStateOf<TestPattern?>(null) }
    // The histogram of the picture on screen, off until switched on in the panel.
    val histogramShown = state.histogramShown
    // How the stage bends the picture now, for the text subtitles over it.
    var overlayWarp by remember { mutableStateOf(ScreenWarp.None) }
    // Burn-in care on an OLED screen (BurnInDrift): the drift's step, counted from the player's start, and where the
    // picture, its subtitles and the histogram have drifted to — nowhere unless the screen is set as OLED.
    var driftStep by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        val start = System.currentTimeMillis()
        while (true) {
            val elapsed = System.currentTimeMillis() - start
            driftStep = elapsed / BurnInDrift.STEP_MS
            delay(BurnInDrift.STEP_MS - elapsed % BurnInDrift.STEP_MS)
        }
    }
    val drift = if (screenSetup.burnInCare) {
        BurnInDrift.offset(driftStep * BurnInDrift.STEP_MS, BurnInDrift.amplitude(screen().height))
    } else {
        0 to 0
    }
    LaunchedEffect(pattern) { if (pattern != null) engine.pause() }
    var shownSize by remember { mutableStateOf(IntSize.Zero) }
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    // The picture on screen as the stage drew it (or as decoded, without a filter), for a snapshot.
    val shownPicture = remember { arrayOfNulls<MediaReader.Picture>(1) }
    // What the last snapshot became — its file, or why there is none — shown for a few seconds.
    var snapshotNote by remember { mutableStateOf<String?>(null) }
    var snapshotNoteUntil by remember { mutableLongStateOf(0L) }
    // For the frame loop, which outlives each composition: the title and the drift as they are now.
    val currentTitle by rememberUpdatedState(playing.title)
    val currentDrift by rememberUpdatedState(drift)

    // The picture on screen saved as a PNG in the Pictures folder, its file named on screen.
    val scope = rememberCoroutineScope()
    fun saveSnapshot(shown: MediaReader.Picture) {
        // A copy: the decoder's picture is not ours to keep while the file is written.
        val still = MediaReader.Picture(shown.ptsMs, shown.width, shown.height, shown.rgba.copyOf())
        val title = currentTitle
        scope.launch {
            snapshotNote = runCatching {
                withContext(Dispatchers.IO) { FrameSnapshot.save(still, title, PicturesFolder.current()) }
            }.fold({ "Picture saved: ${it.path}" }, { "The picture could not be saved: ${it.message ?: it}" })
            snapshotNoteUntil = System.currentTimeMillis() + SNAPSHOT_NOTE_MS
        }
    }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    val isPlaying = state.playing
    var subtitle by remember { mutableStateOf<String?>(null) }
    // The line of the subtitle track shown second, at the top.
    var secondLine by remember { mutableStateOf<String?>(null) }
    var controlsUntil by remember { mutableLongStateOf(System.currentTimeMillis() + CONTROLS_MS) }
    val focus = remember { FocusRequester() }

    // The engine and the stage close after the shared screen has kept the progress (it leaves the composition first).
    DisposableEffect(Unit) {
        onDispose {
            engine.close()
            stage.close()
        }
    }
    // Another video: nothing of the last one is drawn again.
    LaunchedEffect(index) {
        frame = null
        shownPicture[0] = null
        openedAnew[0] = true
    }
    // Film is undone in the engine, before the pictures queue up (see Film).
    LaunchedEffect(picture.deinterlace) { engine.film = picture.deinterlace == PictureAdjustment.Deinterlace.FILM }
    // A chroma upscaler, and an mpv shader hooking the planes (LUMA, CHROMA), work on the decoded planes, which the
    // engine then keeps beside each picture.
    LaunchedEffect(picture.chroma, picture.shader) {
        val planesHooked = picture.shader?.let { com.hawkynt.mediadroyd.player.MpvShaders.library[it] }?.hooksPlanes
        engine.keepPlanes = picture.chroma != PictureAdjustment.Chroma.BILINEAR || planesHooked == true
    }
    // The networks the stage may run: those whose self-tests passed, as of the picture taken last.
    LaunchedEffect(picture) {
        stage.neural = com.hawkynt.mediadroyd.engine.desktop.GlStage.Neural(
            neural, store.neuralMotion, store.neuralEnlargers, store.colorizerPassed,
        )
    }
    // Every window frame: the picture due now — through the stage when the household set filters, the video is HDR,
    // which the stage tone-maps, or libass draws its subtitles, which want the size it is shown at — the subtitles
    // libass draws laid over it, the clock, the end. Smooth motion draws anew at every refresh, field rate at the
    // middle of each picture's time.
    // The screen's refresh, measured from the frames asked for back to back (the frame loop below), and Even frames
    // over it (Settings): the film run a little faster or slower so every frame stays on screen equally long.
    val refresh = remember { RefreshPeriod() }
    // How far the screen and the sound's clock really are from what they say (ClockDrift), measured as it plays.
    val clockDrift = remember { com.hawkynt.mediadroyd.player.ClockDrift() }
    val evenFrames = remember { EvenFrames(store.state.data.settings, refreshMatcher) }
    // The monitor's own mode back once the player closes.
    DisposableEffect(refreshMatcher) { onDispose { refreshMatcher?.restore() } }
    // The station logo found by itself and taken out as the film is decoded (LogoMask's Auto, LiveLogoRemoval).
    val logoRemoval = remember { java.util.concurrent.atomic.AtomicReference<LiveLogoRemoval?>() }
    DisposableEffect(logoRemoval) {
        onDispose {
            engine.pictureFilter = null
            logoRemoval.getAndSet(null)?.close()
        }
    }
    LaunchedEffect(Unit) {
        var lastShown: Any? = null
        var lastLook: Any? = null
        // Black bars (AutoCrop): a sample of the picture every SAMPLE_INTERVAL_MS, judged off the window's thread,
        // afresh for every video; the crop found, for pictures of the size it was found on.
        val autoCrop = AutoCrop()
        var cropVideo: String? = null
        // A tape's colour offset (ChromaShift.Auto): the picture's centre judged every few seconds until it is
        // decided, afresh for every video.
        val chromaAuto = ChromaShift.Auto()
        var chromaVideo: String? = null
        var chromaSampleMs = 0L
        // A tape's torn lines at the bottom (VhsEdges.Auto): the picture's last lines judged every few seconds until
        // decided, afresh for every video.
        val edgesAuto = VhsEdges.Auto()
        var edgesVideo: String? = null
        var edgesSampleMs = 0L
        var lastSampleMs = 0L
        var logoVideo: String? = null
        var crop: PictureCrop? = null
        var staged: MediaReader.Picture? = null
        var drawn = AssPicture.EMPTY
        var drawnSecond = AssPicture.EMPTY
        // libass's subtitles bent as the stage bent the picture they go over (a projector's mirror, flip, keystone),
        // and what they were bent for.
        var shownWarp = ScreenWarp.None
        var bentFor: List<Any>? = null
        var bent = AssPicture.EMPTY
        var bentSecond = AssPicture.EMPTY
        // The part of the video the staged picture shows, for the subtitles libass lays out on the whole video.
        var shownPart: PictureCrop? = null
        var shownPlace: IntArray? = null
        var shownVisible: IntArray? = null
        // A test pattern drawn at the window's size, kept while the pattern and the size stay.
        var still: MediaReader.Picture? = null
        var histogramAtMs = 0L
        var stillOf: TestPattern? = null
        // The screen's refresh, measured from the frames asked for back to back: each picture is picked for the
        // middle of the refresh it shows at (DesktopPlaybackEngine.moment) — a refresh later where the stage hands
        // its pictures out one call late (Presentation.PBO_LAGGED, which NATIVE reads back by in this window) and the
        // last one went through it. Shown by the stage itself, a picture is swapped in at the next refresh.
        val lagged = pictureWindow == null && com.hawkynt.mediadroyd.engine.desktop.Presentation.chosen().readBack ==
            com.hawkynt.mediadroyd.engine.desktop.Presentation.PBO_LAGGED
        var staging = false
        // What the stage's own window was last told to show (Presentation.NATIVE).
        var sceneShown: List<Any>? = null
        var nextLookNs = 0L
        while (true) {
            val frameNs = withFrameNanos { it }
            refresh.refreshed(frameNs)
            val began = System.nanoTime()
            // The refreshes counted against the whole hertz the measured period rounds to, which stays put within a
            // mode; and every quarter second where the sound's clock stands.
            clockDrift.frame(frameNs, Math.round(1e9 / refresh.periodNs).toFloat())
            if (frameNs >= nextLookNs) {
                clockDrift.position(began, engine.positionMs, engine.speed, engine.isPlaying)
                nextLookNs = frameNs + 250_000_000L
            }
            // Another video opened (its frame cleared): nothing of the last one is drawn again.
            if (pictureWindow == null && frame == null || openedAnew[0]) {
                staged = null
                openedAnew[0] = false
                pictureWindow?.scene(null)
                sceneShown = null
            }
            var changed = false
            val aheadMs = (refresh.periodNs / 2 + if (lagged && staging) refresh.periodNs else 0) / 1_000_000
            // A test pattern instead of the video: through the stage with the household's picture and the screen's
            // setup, as the films get them (TestPattern.pictureFor).
            val showing = pattern
            if (showing != null && canvas.width > 0 && canvas.height > 0 && stage.ready) {
                val setup = store.screenSetup(screen().key)
                val look = listOf(showing, canvas, state.shownPicture, setup)
                if (look != lastLook) {
                    lastLook = look
                    lastShown = null
                    val pictureNow = state.picture
                    val w = canvas.width
                    val h = canvas.height
                    val shownPattern = still?.takeIf { it.width == w && it.height == h && stillOf == showing }
                        ?: withContext(Dispatchers.Default) { MediaReader.Picture(0, w, h, showing.render(w, h)) }
                    still = shownPattern
                    stillOf = showing
                    staged = withContext(Dispatchers.Default) {
                        val shownWith = TestPattern.pictureFor(pictureNow)
                        if (pictureWindow != null) {
                            stage.processTexture(shownPattern, shownWith, w, h, warp = ScreenWarp.of(setup))
                            MediaReader.Picture(0, w, h, SHOWN_BY_STAGE)
                        } else {
                            stage.process(shownPattern, shownWith, w, h, warp = ScreenWarp.of(setup))
                        }
                    }
                    shownSize = canvas
                    drawn = AssPicture.EMPTY
                    changed = true
                }
            } else engine.moment(aheadMs, refresh.periodNs)?.let { moment ->
                // The picture as shown: smoothed where Even frames finds no even rate (EvenFrames).
                val chosen = evenFrames.shown(state.shownPicture)
                val fit = state.fit
                val raw = moment.shown
                val nowMs = System.currentTimeMillis()
                // The station logo found by itself (Auto): looked for afresh for every video it is chosen for.
                val logoFor = engine.openedPath.takeIf { chosen.logo?.mode == LogoMask.Mode.AUTO }
                if (logoFor != logoVideo) {
                    logoVideo = logoFor
                    engine.pictureFilter = null
                    logoRemoval.getAndSet(null)?.close()
                    if (logoFor != null) {
                        val removal = LiveLogoRemoval(
                            { MediaReader(logoFor, places.playable(logoFor), decoders = emptyList()) },
                            { engine.positionMs },
                        )
                        logoRemoval.set(removal)
                        engine.pictureFilter = removal::filter
                    }
                }
                if (engine.openedPath != chromaVideo || !chosen.chromaShiftAuto) {
                    chromaVideo = engine.openedPath
                    chromaAuto.restart()
                    chromaSampleMs = 0L
                }
                if (chosen.chromaShiftAuto && !chromaAuto.decided &&
                    nowMs - chromaSampleMs >= ChromaShift.Auto.INTERVAL_MS
                ) {
                    chromaSampleMs = nowMs
                    withContext(Dispatchers.Default) {
                        val (centre, cw, ch) = ChromaShift.centre(raw.rgba, raw.width, raw.height,
                            if (raw.hdr != null) 2 else 1)
                        ChromaShift.estimate(centre, cw, ch)?.let(chromaAuto::add)
                    }
                }
                val picture = if (chosen.chromaShiftAuto) {
                    chosen.copy(chromaShiftX = -chromaAuto.shift.first, chromaShiftY = -chromaAuto.shift.second)
                } else {
                    chosen
                }
                if (engine.openedPath != cropVideo || !picture.cropBlackBars || !stage.ready) {
                    cropVideo = engine.openedPath
                    autoCrop.restart()
                    crop = null
                    lastSampleMs = 0L
                }
                if (picture.cropBlackBars && stage.ready && raw !== lastShown &&
                    nowMs - lastSampleMs >= AutoCrop.SAMPLE_INTERVAL_MS
                ) {
                    lastSampleMs = nowMs
                    crop = withContext(Dispatchers.Default) {
                        val size = AutoCrop.sampleSize(raw.width, raw.height)
                        val deep = if (raw.hdr != null) 2 else 1
                        autoCrop.add(AutoCrop.luma(raw.rgba, raw.width, raw.height, deep, size))
                        autoCrop.crop(raw.width, raw.height).takeUnless { it.isWhole(raw.width, raw.height) }
                    }
                }
                if (engine.openedPath != edgesVideo || !picture.edgesAuto) {
                    edgesVideo = engine.openedPath
                    edgesAuto.restart()
                    edgesSampleMs = 0L
                }
                if (picture.edgesAuto && !edgesAuto.decided && nowMs - edgesSampleMs >= VhsEdges.Auto.INTERVAL_MS) {
                    edgesSampleMs = nowMs
                    withContext(Dispatchers.Default) {
                        edgesAuto.add(VhsEdges.tornLines(VhsEdges.bottomLuma(raw.rgba, raw.width, raw.height,
                            if (raw.hdr != null) 2 else 1)))
                    }
                }
                // The black bars' crop, and a tape's edges cut inside it (VhsEdges, #445).
                val bars = crop?.takeIf { it.left + it.width <= raw.width && it.top + it.height <= raw.height }
                val part = VhsEdges.crop(picture.edges, bars, raw.width, raw.height,
                    if (picture.edgesAuto) edgesAuto.bottom else 0)
                val timing = when {
                    picture.interpolation != PictureAdjustment.Interpolation.OFF -> moment.phase
                    picture.isFieldRate -> moment.phase >= 0.5f
                    else -> null
                }
                // The screen the window is on now: a window moved onto a projector takes the projector's setup.
                val shownOn = screen()
                screenSetup = store.screenSetup(shownOn.key)
                val widening = PictureShape.widening(shownOn.aspect, screenSetup.shape)
                val pixelAspect = PictureShape.pixelAspect(raw.width, raw.height, engine.pixelAspect, picture.aspect)
                val look = listOf(picture, canvas, part, timing, pixelAspect, widening, fit)
                if (raw !== lastShown || look != lastLook) {
                    if (raw !== lastShown) {
                        val at = System.nanoTime()
                        statistics.frameArrived(at)
                        statistics.pictureShown(at)
                    }
                    lastShown = raw
                    lastLook = look
                    // Sized by the picture's true shape: non-square pixels (PAL DV, anamorphic DVD) widened, or the
                    // shape set for a file whose flag is wrong; narrowed by what the screen widens (a lens); then
                    // fitted, filled, stretched or widened panoramic into the window.
                    val drawnWidth = (part?.width ?: raw.width) * pixelAspect / widening
                    val drawnHeight = (part?.height ?: raw.height).toFloat()
                    val drawnAspect = drawnWidth / drawnHeight
                    val laidOut = canvas.width > 0 && canvas.height > 0
                    val panorama = if (fit == PictureFit.PANORAMIC && laidOut) {
                        PictureLayout.panorama(drawnAspect, canvas.width.toFloat() / canvas.height)
                    } else {
                        1f
                    }
                    val (w, h) = if (laidOut) {
                        PictureLayout.size(fit, drawnAspect, canvas.width, canvas.height)
                    } else {
                        drawnWidth.toInt().coerceAtLeast(1) to drawnHeight.toInt().coerceAtLeast(1)
                    }
                    // A projector's mirror, flip and keystone (ScreenWarp); with a keystone the stage draws the
                    // whole window, the picture placed in it as its size puts it.
                    val warp = if (screenSetup.keystoned && laidOut) {
                        ScreenWarp.of(screenSetup, ScreenRect.centred(w, h, canvas.width, canvas.height), panorama)
                    } else {
                        ScreenWarp.of(screenSetup, panorama = panorama)
                    }
                    val (outW, outH) = if (warp.wholeScreen) canvas.width to canvas.height else w to h
                    // Where the subtitles go (AssFrame): the part of the video shown, the picture's place in what the
                    // stage draws (centred on the window with a keystone), and the part of that the window shows
                    // (Fill's overhang cut).
                    shownPart = part
                    shownWarp = warp
                    overlayWarp = warp
                    shownPlace = if (warp.wholeScreen) {
                        intArrayOf((outW - w) / 2, (outH - h) / 2, w, h)
                    } else {
                        intArrayOf(0, 0, outW, outH)
                    }
                    shownVisible = if (laidOut) {
                        val left = maxOf(0, (outW - canvas.width) / 2)
                        val top = maxOf(0, (outH - canvas.height) / 2)
                        intArrayOf(left, top, minOf(outW, left + canvas.width), minOf(outH, top + canvas.height))
                    } else {
                        null
                    }
                    shownSize = IntSize(outW, outH)
                    val throughStage = picture.hasFilters || pixelAspect != 1f || widening != 1f ||
                        warp.drawsLastPass || raw.hdr != null || engine.drawsSubtitles || raw.planes != null
                    staging = throughStage && stage.ready && outW > 0 && outH > 0
                    // Shown by the stage itself, every picture goes through it: it is the one that draws.
                    staged = if (pictureWindow != null) {
                        if (outW > 0 && outH > 0) {
                            withContext(Dispatchers.Default) {
                                stage.processTexture(moment, picture, outW, outH, part, warp)
                            }
                            MediaReader.Picture(raw.ptsMs, outW, outH, SHOWN_BY_STAGE)
                        } else {
                            staged
                        }
                    } else if (staging) {
                        withContext(Dispatchers.Default) { stage.process(moment, picture, outW, outH, part, warp) }
                    } else {
                        raw.eightBit()
                    }
                    changed = true
                }
            }
            // The stage hands out each picture a call late while the next is read back (Presentation.PBO_LAGGED): one
            // still being read back is collected at the next refresh, so a paused picture or a still shows too.
            if (!changed && stage.behind) {
                withContext(Dispatchers.Default) { stage.latest() }?.let {
                    staged = it
                    changed = true
                }
            }
            staged?.let { base ->
                // Off the window's thread: libass's first font lookup, or a heavy sign, takes its time.
                // The place and the part shown are for what the stage drew; a picture straight from the decoder
                // fills itself. No subtitles over a test pattern.
                val asStaged = base.width == shownSize.width && base.height == shownSize.height
                if (showing == null) {
                    withContext(Dispatchers.Default) {
                        engine.subtitlePicture(
                            base.width, base.height, shownPart,
                            shownPlace.takeIf { asStaged }, shownVisible.takeIf { asStaged },
                        )
                    }?.let {
                        drawn = it
                        changed = true
                    }
                }
                withContext(Dispatchers.Default) {
                    engine.secondSubtitlePicture(
                        base.width, base.height, shownPart,
                        shownPlace.takeIf { asStaged }, shownVisible.takeIf { asStaged },
                    )
                }?.let {
                    drawnSecond = it
                    changed = true
                }
                if (changed || pictureWindow != null) {
                    val warp = if (showing == null) shownWarp else ScreenWarp.None
                    val key = listOf(drawn, drawnSecond, warp, base.width, base.height)
                    if (key != bentFor) {
                        bentFor = key
                        bent = drawn.bent(warp, base.width, base.height)
                        bentSecond = drawnSecond.bent(warp, base.width, base.height)
                    }
                }
                if (pictureWindow != null) {
                    // Placed as this window would draw it, the subtitles over it in the stage's window; what changed
                    // only, sent on.
                    val place = PicturePlacement.shown(
                        canvas.width, canvas.height, shownSize.width, shownSize.height, base.width, base.height,
                        currentDrift.first, currentDrift.second,
                    )
                    val scene = listOf(place.toList(), base.width, base.height, bent, bentSecond)
                    if (scene != sceneShown) {
                        sceneShown = scene
                        pictureWindow.scene(
                            com.hawkynt.mediadroyd.engine.desktop.PictureWindow.Scene(
                                place, base.width, base.height, listOf(bent, bentSecond),
                            ),
                        )
                    }
                    // Its pixels read back only for what asks for them: a snapshot, the histogram twice a second.
                    val wanted = demand.wanted(System.currentTimeMillis(), state.histogramShown)
                    if (wanted.any) {
                        withContext(Dispatchers.Default) { stage.readBackShown() }?.let { read ->
                            bent.blendInto(read.rgba, read.width, read.height)
                            bentSecond.blendInto(read.rgba, read.width, read.height)
                            shownPicture[0] = read
                            if (wanted.snapshot) saveSnapshot(read)
                            if (wanted.histogram) {
                                state.histogram = withContext(Dispatchers.Default) {
                                    Histogram.of(read.rgba, read.width, read.height)
                                }
                            }
                        }
                    }
                } else if (changed) {
                    val shown = if (bent.isEmpty && bentSecond.isEmpty) {
                        base
                    } else {
                        MediaReader.Picture(base.ptsMs, base.width, base.height, base.rgba.copyOf())
                            .also {
                                bent.blendInto(it.rgba, it.width, it.height)
                                bentSecond.blendInto(it.rgba, it.width, it.height)
                            }
                    }
                    shownPicture[0] = shown
                    frame = bitmap.of(shown)
                    // Counted twice a second off the window's thread, as the stage drew the picture.
                    val nowMs = System.currentTimeMillis()
                    if (state.histogramShown && nowMs - histogramAtMs >= HISTOGRAM_MS) {
                        histogramAtMs = nowMs
                        state.histogram = withContext(Dispatchers.Default) {
                            Histogram.of(shown.rgba, shown.width, shown.height)
                        }
                    }
                }
            }
            position = engine.positionMs
            duration = engine.durationMs
            subtitle = engine.subtitle()
            secondLine = engine.secondSubtitleLine()
            // Done well within a refresh: the next frame is asked for at once, so the gap to it is one refresh.
            if (System.nanoTime() - began < refresh.periodNs / 2) refresh.askedAgain()
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // The screen stays on while a video plays — from the window's thread, which Windows ties the state to.
    val keeper = remember { ScreenKeeper.forThisSystem() }
    LaunchedEffect(isPlaying) {
        keeper.keepOn(isPlaying)
        DesktopPreparing.playing = isPlaying
    }
    DisposableEffect(keeper) { onDispose { keeper.close() } }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(250)
        }
    }
    val controlsShown = now < controlsUntil || !isPlaying

    fun togglePlay() = if (engine.isPlaying) engine.pause() else engine.play()

    // The media keys and the system's now-playing panel drive this player while it is open.
    DisposableEffect(Unit) {
        mediaKeys.onCommand = { command ->
            when (command) {
                MediaCommand.PLAY -> engine.play()
                MediaCommand.PAUSE -> engine.pause()
                MediaCommand.PLAY_PAUSE -> togglePlay()
                MediaCommand.STOP -> onExit()
                MediaCommand.NEXT -> session.next()
                MediaCommand.PREVIOUS -> session.previous()
            }
        }
        onDispose {
            mediaKeys.onCommand = {}
            mediaKeys.show(null)
        }
    }
    LaunchedEffect(index, isPlaying, duration) {
        mediaKeys.show(NowPlaying(playing.title, isPlaying, index > 0, session.hasNext, duration))
    }

    // Every few seconds, and at once for a new speed: the film's rate, the speed and the screen's refresh again.
    LaunchedEffect(state.speed) {
        while (true) {
            // Off the window's thread: asking the system for its monitors' modes and switching one take their time.
            val shownOn = screen()
            val skew = clockDrift.skew
            val realHz = clockDrift.realHz
            withContext(Dispatchers.IO) {
                evenFrames.plan(engine.frameRate, state.speed, refresh.periodNs, skew, realHz) {
                    refreshMatcher?.let { matcher ->
                        RefreshMatcher.outputAt(matcher.outputs(), shownOn.x, shownOn.y, shownOn.scale)
                    }
                }
            }
            engine.speed = state.speed * evenFrames.speedFactor
            delay(EVEN_FRAMES_MS)
        }
    }

    // The picture on screen saved as a PNG; shown by the stage itself, it is read back for that at the next frame.
    fun snapshot() {
        if (pictureWindow != null) demand.askSnapshot() else shownPicture[0]?.let(::saveSnapshot)
    }

    val check: PictureTry = { candidate, say ->
        withContext(Dispatchers.Default) { PictureTrial.check(candidate, trial, say) }
    }
    val platform = object : PlayerPlatform {
        // Films rendered ahead on this computer while no film plays (#456).
        override val preparations = DesktopPreparing.of(AppFolder.current())

        // Intros and credits found by their sound: FFmpeg's decoding and Chromaprint's fingerprint (SoundPrints).
        override fun soundPrint(location: String, closing: Boolean) =
            com.hawkynt.mediadroyd.engine.desktop.SoundPrints.of(location, places.playable(location), closing)

        // And by their pictures where the sound does not tell: FFmpeg's pictures, shrunk to gray (PicturePrints).
        override fun pictures(location: String, closing: Boolean) =
            com.hawkynt.mediadroyd.engine.desktop.PicturePrints.of(
                location, places.playable(location), closing,
                keepText = neural.loaded && neural.ready(com.hawkynt.mediadroyd.player.NeuralModels.PPOCR),
            )

        // And the second around an edge of the credits frame by frame, to the frame (#557).
        override fun picturesBetween(location: String, fromMs: Long, toMs: Long, stepMs: Long) =
            com.hawkynt.mediadroyd.engine.desktop.PicturePrints.between(
                location, places.playable(location), fromMs, toMs, stepMs,
            )

        // And by their text where the pictures show no black and text frames: PP-OCRv5 on ncnn (CreditReads).
        override fun readText(location: String, at: (durationMs: Long) -> List<Long>) =
            com.hawkynt.mediadroyd.engine.desktop.CreditReads.read(location, places.playable(location), neural, at)

        override fun recognise(gray: ByteArray) =
            com.hawkynt.mediadroyd.engine.desktop.CreditReads.recognise(neural, gray)

        // The film's sound read once for every analysis of it (FilmSound, #535): FFmpeg's sound at 16 kHz.
        override fun log(message: String) = System.err.println("MediaDroyd.Measure: $message")

        override fun openSound(location: String, fromMs: Long, near: Boolean) =
            com.hawkynt.mediadroyd.engine.desktop.SpeechReads.open(location, places.playable(location), fromMs, near)

        override fun modelFolder(download: com.hawkynt.mediadroyd.player.NeuralModels.Download) =
            neural.folder(download)

        override fun openWhisper(model: com.hawkynt.mediadroyd.player.WhisperModels.Entry): Long =
            if (!com.hawkynt.mediadroyd.engine.desktop.NativeNetworks.loaded) {
                0L
            } else {
                com.hawkynt.mediadroyd.player.NativeWhisper.open(File(neural.folder(model.download), model.file).path)
            }

        // Spoken subtitles (#531): Piper's voices on ONNX Runtime, in the models folder; espeak-ng where carried.
        override val espeak get() = com.hawkynt.mediadroyd.engine.desktop.EspeakLibrary.dataDir != null

        override fun voiceReady(voice: com.hawkynt.mediadroyd.player.PiperVoices.Entry) =
            com.hawkynt.mediadroyd.player.ModelFolder.ready(neural.folder(voice.download), voice.download)

        override fun fetchVoice(voice: com.hawkynt.mediadroyd.player.PiperVoices.Entry, progress: (Float) -> Unit) =
            com.hawkynt.mediadroyd.player.ModelFolder.fetch(neural.folder(voice.download), voice.download, progress)

        override fun speaker(voice: com.hawkynt.mediadroyd.player.PiperVoices.Entry):
            com.hawkynt.mediadroyd.player.Dub.LineSpeaker? = runCatching {
            com.hawkynt.mediadroyd.engine.desktop.EspeakLibrary.speaker(neural.folder(voice.download), voice)
        }.getOrNull()

        // The people's references for the original voices (#533), in the app-data folder on this computer.
        override fun cloneFolder() = java.io.File(AppFolder.current(), "clones")

        override fun originalVoices(engine: com.hawkynt.mediadroyd.player.VoiceClones.Engine, say: (String) -> Unit) =
            DesktopVoiceClones.runtime.helper(engine, say)

        // The speaker network for a voice per character (#532).
        override fun speakerNetworkReady() = com.hawkynt.mediadroyd.player.SpeakerEmbedder.DOWNLOAD.let {
            com.hawkynt.mediadroyd.player.ModelFolder.ready(neural.folder(it), it)
        }

        override fun fetchSpeakerNetwork(progress: (Float) -> Unit) =
            com.hawkynt.mediadroyd.player.SpeakerEmbedder.DOWNLOAD.let {
                com.hawkynt.mediadroyd.player.ModelFolder.fetch(neural.folder(it), it, progress)
            }

        override fun speakerEmbedder() = runCatching {
            val download = com.hawkynt.mediadroyd.player.SpeakerEmbedder.DOWNLOAD
            if (!com.hawkynt.mediadroyd.player.ModelFolder.ready(neural.folder(download), download)) {
                return@runCatching null
            }
            com.hawkynt.mediadroyd.player.SpeakerEmbedder(
                java.io.File(neural.folder(download), com.hawkynt.mediadroyd.player.SpeakerEmbedder.MODEL),
            )
        }.getOrNull()

        override val commands = PlayerCommand.entries.toSet()
        override val subtitlesByTrack = true
        override val controlsVisible = controlsShown

        override fun showControls() {
            controlsUntil = System.currentTimeMillis() + CONTROLS_MS
        }

        override fun hideControls() = Unit

        override fun fileOf(location: String) = places.file(location)

        // Off the window's thread: on a network source, finding the files beside it and opening it take round trips.
        override suspend fun open(request: MediaRequest) = withContext(Dispatchers.IO) { engine.open(request) }

        override fun snapshot() = snapshot()
        override fun fullScreen() = onFullScreen()
        override fun leave() = onExit()
        override fun back() = if (fullScreen) onFullScreen() else onExit()

        // Any key brings the controls up for a while.
        override fun onKey(event: KeyEvent): Boolean {
            if (event.type == KeyEventType.KeyDown) showControls()
            return false
        }

        override fun facts(): com.hawkynt.mediadroyd.player.PlaybackChain.Facts {
            val shownOn = screen()
            return playbackFacts(
                location = playing.videoPath,
                report = engine.report,
                videoDecoder = engine.hardwareDecoder?.label ?: "FFmpeg",
                audioDecoder = "FFmpeg",
                picture = state.picture,
                fit = state.fit.label,
                zoom = 1f,
                screen = shownOn.name,
                screenWidth = (shownOn.height * shownOn.aspect).toInt(),
                screenHeight = shownOn.height,
                refreshHz = 0f,
                loudnessDb = sound.loudnessDb,
                nightMode = nightMode,
                evenLoudness = sound.evenLoudness,
                replayGainDb = null,
                speed = state.speed,
                delayMs = sound.audioDelayMs,
                spatial = false,
                device = "this computer's output",
                subtitleDelayMs = subtitleLook.delayMs,
            )
        }

        override fun trackName(track: Track) = com.hawkynt.mediadroyd.desktop.trackName(track)

        // Kept as the household's speed; played with Even frames' small change.
        override fun onSpeed(speed: Float): Float {
            val clamped = (kotlin.math.round(speed * 20f) / 20f)
                .coerceIn(PlaybackMath.SPEED_MIN, PlaybackMath.SPEED_MAX)
            engine.speed = clamped * evenFrames.speedFactor
            store.speed = clamped
            return clamped
        }

        override val speedFactor get() = evenFrames.speedFactor
        override val pictureCheck = check
        override val colorizers = offeredColorizers
        override val logoAuto = true
        override val neuralModels = DesktopNeuralModels
        override val overlayPlace = Modifier.offset { IntOffset(drift.first, drift.second) }
            .padding(top = 72.dp, start = 12.dp)

        // Over the stage's own window the screen is see-through — all but invisibly tinted, so a window system that
        // passes clicks through clear pixels (Win32's layered windows) still hands them to the controls.
        override val background = if (pictureWindow != null) SEE_THROUGH else Color.Black

        override val screenModifier = Modifier.focusRequester(focus).focusable()
            .onPointerEvent(PointerEventType.Move) { controlsUntil = System.currentTimeMillis() + CONTROLS_MS }

        @Composable
        override fun BoxScope.Stage() {
            Canvas(Modifier.fillMaxSize().onSizeChanged { canvas = it }) {
                frame?.let { drawShown(it, shownSize, IntOffset(drift.first, drift.second)) }
            }
            val drifted = Modifier.offset { IntOffset(drift.first, drift.second) }
            // The text subtitles bent as the picture is (ScreenWarp.overlayMatrix): read the right way round on a
            // rear-projection screen, on the picture on a keystoned one.
            Box(
                Modifier.fillMaxSize().drawWithContent {
                    val bend = overlayWarp
                    if (!bend.bendsOverlays) {
                        drawContent()
                        return@drawWithContent
                    }
                    drawContext.canvas.save()
                    drawContext.canvas.concat(composeMatrix(bend.overlayMatrix(size.width, size.height)))
                    drawContent()
                    drawContext.canvas.restore()
                },
            ) {
                // Sized and raised by the window's height as the phone sizes them by its screen's (SubtitleLook).
                val density = androidx.compose.ui.platform.LocalDensity.current
                val textSize = with(density) { (subtitleLook.textSizeFraction * canvas.height).toSp() }
                val above = with(density) { (subtitleLook.bottomPaddingFraction * canvas.height).toDp() }
                // Heard, not shown, while the voice-over speaks them where the household chose so (#542).
                subtitle?.takeIf { !state.linesHidden }?.let { line ->
                    SubtitleLine(
                        line,
                        subtitleLook,
                        textSize,
                        Modifier.align(Alignment.BottomCenter).then(drifted).padding(
                            start = 48.dp,
                            end = 48.dp,
                            bottom = if (controlsShown) maxOf(120.dp, above) else above,
                        ),
                    )
                }
                secondLine?.takeIf { !state.linesHidden }?.let { line ->
                    SubtitleLine(
                        line,
                        subtitleLook,
                        textSize,
                        Modifier.align(Alignment.TopCenter).then(drifted)
                            .padding(start = 48.dp, end = 48.dp, top = 40.dp),
                    )
                }
            }
        }

        // The time bar, play and pause, the next video, the time, full screen.
        @Composable
        override fun BoxScope.Controls() {
            if (!controlsShown) return
            Column(
                Modifier.fillMaxWidth().align(Alignment.BottomStart)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))).padding(16.dp),
            ) {
                Slider(
                    value = if (duration > 0) position.toFloat() / duration else 0f,
                    onValueChange = { engine.seekTo((it * duration).toLong()) },
                    colors = SliderDefaults.colors(
                        thumbColor = MaterialTheme.colorScheme.primary,
                        activeTrackColor = MaterialTheme.colorScheme.primary,
                    ),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { togglePlay() }) {
                        Icon(
                            if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play or pause",
                            tint = Color.White, modifier = Modifier.size(36.dp),
                        )
                    }
                    if (session.hasNext) {
                        IconButton(onClick = { session.next() }) {
                            Icon(Icons.Default.SkipNext, "Next", tint = Color.White)
                        }
                    }
                    Text("${clock(position)} · ${clock(duration)}", color = Color.White, fontSize = 15.sp)
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onFullScreen) {
                        Icon(
                            if (fullScreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            "Full screen", tint = Color.White,
                        )
                    }
                }
            }
        }

        // Loudness, even loudness, night mode and the audio delay of this computer's output.
        @Composable
        override fun ColumnScope.GearSound() {
            DesktopSoundRows(
                sound,
                onSound = {
                    sound = it
                    store.sound = it
                },
                nightMode = nightMode,
                onNightMode = {
                    nightMode = it
                    store.state.data.settings.nightMode = it
                    store.state.save()
                },
            )
        }

        @Composable
        override fun ColumnScope.GearAfterPictureSize() {
            DesktopHistogramRow(state.histogramShown) {
                state.histogramShown = it
                if (!it) state.histogram = null
            }
        }

        // Video decoding with the decoder in use, this monitor's setup and its test patterns.
        @Composable
        override fun ColumnScope.GearEnd() {
            DesktopDecodingRows(
                softwareDecoding,
                onSoftware = {
                    softwareDecoding = it
                    store.softwareDecoding = it
                    engine.softwareDecoding = it
                },
                hardwareDecoder = engine.hardwareDecoder?.label,
            )
            DesktopScreenRows(
                screen().name,
                screenSetup,
                onSetup = {
                    screenSetup = it
                    store.setScreenSetup(screen().key, it)
                },
                pattern = pattern,
                onPattern = { pattern = it },
            )
        }

        // What the last snapshot became: its file, or why there is none.
        @Composable
        override fun BoxScope.Overlays() {
            snapshotNote?.takeIf { now < snapshotNoteUntil }?.let { note ->
                Text(
                    note, color = Color.White, fontSize = 16.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 72.dp)
                        .background(Color(0xCC000000), MaterialTheme.shapes.small).padding(12.dp),
                )
            }
        }
    }
    PlayerScreen(state, platform)
}

/**
 * A subtitle line: white, with a dark outline that keeps it readable over any picture, at [size]; on a dark box where
 * the [look] asks for one.
 */
@Composable
private fun SubtitleLine(
    text: String,
    look: com.hawkynt.mediadroyd.player.SubtitleLook,
    size: androidx.compose.ui.unit.TextUnit,
    modifier: Modifier,
) {
    val boxed = if (look.box) Modifier.background(Color(0xB3000000)).padding(horizontal = 8.dp) else Modifier
    Box(modifier.then(boxed)) {
        val style = TextStyle(fontSize = size, textAlign = TextAlign.Center, lineHeight = size * 1.25f)
        Text(text, style = style.copy(color = Color.Black, drawStyle = Stroke(width = 6f, join = StrokeJoin.Round)))
        Text(text, style = style.copy(color = Color.White))
    }
}

/**
 * [image] centred at [shown], the size the picture size gave it (PictureLayout) — larger than the canvas for Fill, its
 * overhang cut; before that is known, as large as the canvas allows, its shape kept. Moved by [drift] (BurnInDrift).
 * Placed as the stage's own window places it (PicturePlacement).
 */
private fun DrawScope.drawShown(image: ImageBitmap, shown: IntSize, drift: IntOffset = IntOffset.Zero) {
    val at = PicturePlacement.shown(
        size.width.toInt(), size.height.toInt(), shown.width, shown.height, image.width, image.height, drift.x, drift.y,
    )
    drawImage(image, dstOffset = IntOffset(at[0], at[1]), dstSize = IntSize(at[2], at[3]))
}

private const val CONTROLS_MS = 3_000L

/**
 * A 3 × 3 projective matrix, row by row (ScreenWarp.overlayMatrix), as Compose's 4 × 4 one, which carries the
 * perspective row as well.
 */
internal fun composeMatrix(m: FloatArray): androidx.compose.ui.graphics.Matrix =
    androidx.compose.ui.graphics.Matrix().apply {
        this[0, 0] = m[0]
        this[1, 0] = m[1]
        this[3, 0] = m[2]
        this[0, 1] = m[3]
        this[1, 1] = m[4]
        this[3, 1] = m[5]
        this[0, 3] = m[6]
        this[1, 3] = m[7]
        this[3, 3] = m[8]
    }

/** How often the histogram is counted. */
private const val HISTOGRAM_MS = 500L

/** How long a snapshot's file stays named on screen. */
private const val SNAPSHOT_NOTE_MS = 5_000L

/** How often Even frames looks at the film's rate, the speed and the screen's refresh again. */
private const val EVEN_FRAMES_MS = 3_000L

/** The player's background over the stage's own window: black at the least alpha there is. */
private val SEE_THROUGH = Color(0x01000000)

/** The pixels of a picture the stage shows itself (Presentation.NATIVE): none here, its size alone. */
private val SHOWN_BY_STAGE = ByteArray(0)
