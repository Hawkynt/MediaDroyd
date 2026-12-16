package com.hawkynt.mediadroyd.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hawkynt.mediadroyd.player.VoiceBoost
import com.hawkynt.mediadroyd.player.DecodedBuffer
import com.hawkynt.mediadroyd.player.PictureSize
import com.hawkynt.mediadroyd.state.Settings
import com.hawkynt.mediadroyd.state.StateStore
import com.hawkynt.mediadroyd.ui.platform.LocalSettingsPlatform
import com.hawkynt.mediadroyd.ui.platform.PlatformSetting

/** The four digits spoken as words — a child who cannot read cannot enter them. */
private val DigitWords = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

/**
 * The parent gate. Every visit draws a fresh random four-digit PIN and shows it on screen as words,
 * big enough to read from a sofa: grown-ups read the words and tap the digits, small children see
 * four words they cannot read yet. Nothing to remember, nothing stored.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PinGate(
    onUnlocked: () -> Unit,
) {
    val pin = remember { (1000..9999).random().toString() }
    var entered by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }

    fun submit(digits: String) {
        if (digits == pin) {
            onUnlocked()
        } else {
            wrong = true
            entered = ""
        }
    }

    fun press(d: Char) {
        wrong = false
        val next = (entered + d).take(4)
        entered = next
        if (next.length == 4) submit(next)
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A phone in landscape has no room for a keypad of four rows: the keys go in one wrapping row.
        val short = maxHeight < SHORT_SCREEN
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                "Settings are for grown-ups — tap these four numbers",
                fontSize = 22.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(if (short) 8.dp else 16.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally)) {
                pin.forEach { digit ->
                    Text(
                        DigitWords[digit - '0'],
                        fontSize = if (short) 32.sp else 40.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.height(if (short) 4.dp else 12.dp))
            Text(
                when {
                    wrong -> "That was not it — try the words again"
                    entered.isEmpty() -> "•".repeat(4)
                    else -> "•".repeat(entered.length) + "○".repeat(4 - entered.length)
                },
                fontSize = if (wrong) 18.sp else 28.sp,
                color = if (wrong) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(if (short) 8.dp else 16.dp))
            val keyHeight = if (short) 60.dp else 72.dp
            @Composable
            fun Key(d: Char) = Button(
                onClick = { press(d) },
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.height(keyHeight).width(88.dp),
            ) { Text(d.toString(), fontSize = 30.sp) }

            @Composable
            fun Clear() = OutlinedButton(
                onClick = { entered = "" },
                modifier = Modifier.height(keyHeight).width(88.dp),
            ) { Text("Clear", fontSize = 18.sp) }

            @Composable
            fun Back() = Button(
                onClick = { entered = entered.dropLast(1) },
                modifier = Modifier.height(keyHeight).width(88.dp),
            ) { Text("←", fontSize = 26.sp) }

            if (short) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    "1234567890".forEach { Key(it) }
                    Clear()
                    Back()
                }
            } else {
                listOf("123", "456", "789").forEach { rowDigits ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { rowDigits.forEach { Key(it) } }
                    Spacer(Modifier.height(12.dp))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Clear()
                    Key('0')
                    Back()
                }
            }
        }
    }
}

/** Below this height the gate's keypad goes in one wrapping row. */
private val SHORT_SCREEN = 560.dp

/**
 * The guarded settings: playback defaults, picture and sound, languages, and
 * the maximum age for the library. Every change is saved straight away. A row only some platforms act on shows
 * where this one does (LocalSettingsPlatform).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    store: StateStore,
    onChangeFolder: () -> Unit,
    unreachable: Set<String> = emptySet(),
    onAddDeviceFolder: () -> Unit = {},
    onSourcesChanged: () -> Unit = {},
    /** Past the parent gate from the start: for documentation and checks only. */
    unlockedAtStart: Boolean = false,
) {
    var unlocked by remember { mutableStateOf(unlockedAtStart) }
    if (!unlocked) {
        PinGate(onUnlocked = { unlocked = true })
        return
    }

    val platform = LocalSettingsPlatform.current
    fun offers(setting: PlatformSetting) = setting in platform.offered
    val settings = store.data.settings
    var defaultPicture by remember { mutableStateOf(store.defaultPicture()) }
    fun update(block: (Settings) -> Unit) {
        block(settings)
        store.save()
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    ) {
        Text("Settings", fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        SourcesSection(
            store = store,
            unreachable = unreachable,
            onChangeMainFolder = onChangeFolder,
            onAddDeviceFolder = onAddDeviceFolder,
            onChanged = onSourcesChanged,
        )
        Spacer(Modifier.height(24.dp))

        Text("Playback", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        if (offers(PlatformSetting.BINGE_WATCHING)) {
            SwitchRow(
                label = "Binge-watch shows",
                detail = "When an episode ends, the next one starts.",
                checked = settings.bingeWatching,
                onChange = { c -> update { it.bingeWatching = c } },
            )
        }
        if (offers(PlatformSetting.SKIP_INTRO_CREDITS)) {
            SwitchRow(
                label = "Skip intros and credits",
                detail = "Jumps over intros and ends an episode at its credits: where its chapters or an .edl " +
                    "file mark them, else found by the sound it shares with the episodes around it.",
                checked = settings.skipIntroCredits,
                onChange = { c -> update { it.skipIntroCredits = c } },
            )
        }
        if (offers(PlatformSetting.MATCH_REFRESH_RATE) || offers(PlatformSetting.EVEN_FRAMES) ||
            offers(PlatformSetting.AUDIO_PASSTHROUGH)
        ) {
            Spacer(Modifier.height(8.dp))
            Text("TV and AV receiver", fontSize = 18.sp)
        }
        if (offers(PlatformSetting.MATCH_REFRESH_RATE)) {
            SwitchRow(
                label = "Match the refresh rate",
                detail = "The TV switches to the film's frame rate (or a multiple), so camera pans do not judder.",
                checked = settings.matchRefreshRate,
                onChange = { c -> update { it.matchRefreshRate = c } },
            )
        }
        if (offers(PlatformSetting.EVEN_FRAMES)) EvenFrames(settings, ::update)
        if (offers(PlatformSetting.AUDIO_PASSTHROUGH)) {
            SwitchRow(
                label = "Audio passthrough",
                detail = "Surround sound goes untouched to an AV receiver over HDMI, where the device supports it.",
                checked = settings.audioPassthrough,
                onChange = { c -> update { it.audioPassthrough = c } },
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("Video decoding", fontSize = 18.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = !settings.softwareVideoDecoding,
                onClick = { update { it.softwareVideoDecoding = false } },
                label = { Text("Hardware (recommended)", fontSize = 16.sp) },
            )
            FilterChip(
                selected = settings.softwareVideoDecoding,
                onClick = { update { it.softwareVideoDecoding = true } },
                label = { Text("Software", fontSize = 16.sp) },
            )
        }
        Text(
            if (settings.softwareVideoDecoding) {
                "Software decoding drains the battery fast and can stutter on large videos. It is meant for " +
                    "videos that otherwise do not play at all or only with errors."
            } else {
                "The device's own decoders play the picture; the built-in software decoder only steps in " +
                    "for videos they cannot play."
            },
            fontSize = 14.sp,
            color = if (settings.softwareVideoDecoding) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (offers(PlatformSetting.HDR_TONE_MAPPING)) {
            SwitchRow(
                label = "HDR on this screen",
                detail = if (settings.hdrToneMapping) {
                    "Where the screen cannot show HDR, MediaDroyd brings it down itself (BT.2390, measured scene " +
                        "by scene), so HDR videos look the same on every device and the picture filters work on " +
                        "them too."
                } else {
                    "Where the screen cannot show HDR, the device brings it down — however its decoder does; the " +
                        "picture filters skip HDR videos."
                },
                checked = settings.hdrToneMapping,
                onChange = { c -> update { it.hdrToneMapping = c } },
            )
        }
        if (offers(PlatformSetting.LARGE_VIDEO)) LargeVideo(settings, ::update)
        if (offers(PlatformSetting.DECODED_BUFFER)) {
            Spacer(Modifier.height(8.dp))
            DecodedBufferSetting(
                unit = runCatching { DecodedBuffer.Unit.valueOf(settings.bufferUnit) }
                    .getOrDefault(DecodedBuffer.Unit.SECONDS),
                value = settings.bufferValue,
                ceiling = DecodedBuffer.ceilingBytes(platform.memoryBytes),
                onChange = { unit, value ->
                    update {
                        it.bufferUnit = unit.name
                        it.bufferValue = value
                    }
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("Default speed", fontSize = 18.sp)
        SpeedSlider(settings.defaultSpeed, { s -> update { it.defaultSpeed = s } }, Modifier.fillMaxWidth())
        SliderRow(
            label = "Loudness",
            value = settings.loudness,
            range = -12f..12f,
            valueText = "${settings.loudness.toInt()} dB",
            onValueChange = { v -> update { it.loudness = v } },
        )
        // Clearer voices (VoiceBoost, #452): dialogue raised against music and effects, for TV speakers and phones.
        SliderRow(
            label = "Clearer voices",
            value = settings.voices,
            range = 0f..VoiceBoost.MAX_DB,
            valueText = if (settings.voices < 0.5f) "off" else "+${kotlin.math.round(settings.voices).toInt()} dB",
            onValueChange = { v -> update { it.voices = kotlin.math.round(v) } },
        )
        // The equalizer (#451): the household's; the gear changes it for the output playing, which keeps that.
        Spacer(Modifier.height(8.dp))
        Text("Equalizer", fontSize = 18.sp)
        Text(
            "Every output plays this until the gear changes it for that output — the speaker, a headset.",
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        EqualizerControls(settings.equalizer, { e -> update { it.equalizer = e } })
        // Sound around you on headphones (HeadphoneSound, #453): crossfeed for stereo, virtual surround for 5.1/7.1.
        SwitchRow(
            label = "Sound around you on headphones",
            detail = "Stereo no longer hard left and right, and 5.1 or 7.1 heard from around you, as from " +
                "loudspeakers in the room." +
                if (offers(PlatformSetting.HEADPHONES_IN_USE)) "" else " Only while headphones play the sound.",
            checked = settings.headphoneSound,
            onChange = { c -> update { it.headphoneSound = c } },
        )
        if (offers(PlatformSetting.HEADPHONES_IN_USE) && settings.headphoneSound) {
            SwitchRow(
                label = "Headphones in use",
                detail = "This computer cannot tell headphones from loudspeakers: switch on while listening on " +
                    "headphones.",
                checked = settings.headphonesInUse,
                onChange = { c -> update { it.headphonesInUse = c } },
            )
        }
        // The actors' own voices, imitated on this computer (VoiceClones, #533): the household's choice, off unless
        // switched on, for its own copies; the engine's licence named with it.
        if (offers(PlatformSetting.ORIGINAL_VOICES)) {
            SwitchRow(
                label = "Original voices in the voice-over",
                detail = "Each actor's lines spoken in an imitation of their own voice, made from the film on this " +
                    "computer's NVIDIA graphics card. The first time, the app sets the engine up by itself — several " +
                    "GB, while the usual voices speak. Nothing leaves this computer. Only for your own copies; the " +
                    "voices are always marked as imitated." + (platform.originalVoicesNote?.let { " $it" } ?: ""),
                checked = settings.originalVoices,
                onChange = { c -> update { it.originalVoices = c } },
            )
            if (settings.originalVoices) {
                Text("Engine", fontSize = 16.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.hawkynt.mediadroyd.player.VoiceClones.Engine.entries.forEach { engine ->
                        FilterChip(
                            selected = settings.originalVoicesEngine == engine.id,
                            onClick = { update { it.originalVoicesEngine = engine.id } },
                            label = { Text(engine.label, fontSize = 15.sp) },
                        )
                    }
                }
                val engine = com.hawkynt.mediadroyd.player.VoiceClones.Engine.of(settings.originalVoicesEngine)
                Text(
                    "${engine.label}: ${engine.licence}." +
                        if (engine.commercialUse) "" else " Choosing it, you accept that licence: not for any " +
                            "commercial use.",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        SwitchRow(
            label = "Even loudness",
            detail = "Every film and song plays about as loud as the last: by its ReplayGain tags where it has them, " +
                "else measured as it plays (EBU R128).",
            checked = settings.evenLoudness,
            onChange = { c -> update { it.evenLoudness = c } },
        )
        Spacer(Modifier.height(16.dp))
        Text("Default picture", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text(
            "Every video starts with this; the gear in the player changes one video on its own.",
            fontSize = 15.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // The folder of mpv user shaders (.glsl) and .cube tables: picked once and kept, or the platform's own; its
        // shaders offered below, its tables as looks in the gear and as calibrations under Screens.
        if (offers(PlatformSetting.SHADER_FOLDER)) {
            var shaderCount by remember { mutableStateOf(com.hawkynt.mediadroyd.player.MpvShaders.choices.size) }
            var lutCount by remember { mutableStateOf(com.hawkynt.mediadroyd.player.CubeLuts.choices.size) }
            val shaderFolder = platform.rememberShaderFolder {
                shaderCount = com.hawkynt.mediadroyd.player.MpvShaders.choices.size
                lutCount = com.hawkynt.mediadroyd.player.CubeLuts.choices.size
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                Text(
                    if (!platform.hasShaderFolder) {
                        "No folder of mpv shaders"
                    } else {
                        "mpv shaders found: $shaderCount, .cube tables: $lutCount"
                    },
                    fontSize = 16.sp,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = shaderFolder) { Text("Shader folder…", fontSize = 16.sp) }
            }
        }
        PictureSliders(
            picture = defaultPicture,
            onChange = { defaultPicture = it },
            onDone = {
                update {
                    it.brightness = defaultPicture.brightness
                    it.gamma = defaultPicture.gamma
                    it.contrast = defaultPicture.contrast
                    it.saturation = defaultPicture.saturation
                    it.hue = defaultPicture.hue
                    it.tint = defaultPicture.tint
                    it.temperature = defaultPicture.temperature
                    it.sharpness = defaultPicture.sharpness
                    it.clarity = defaultPicture.clarity
                    it.denoise = 0
                    it.noise = defaultPicture.noise
                    it.deinterlace = defaultPicture.deinterlace.name
                    it.upscaler = defaultPicture.upscaler.name
                    it.interpolation = defaultPicture.interpolation.name
                    it.fieldRate = defaultPicture.fieldRate
                    it.upscalerStrength = defaultPicture.upscalerStrength
                    it.deband = defaultPicture.deband
                    it.cropBlackBars = defaultPicture.cropBlackBars
                    it.chroma = defaultPicture.chroma.name
                    it.upscalerModel = defaultPicture.upscalerModel
                    it.upscalerTta = defaultPicture.upscalerTta
                    it.deblock = defaultPicture.deblock
                    it.dering = defaultPicture.dering
                    it.shader = defaultPicture.shader
                    it.temporalDenoise = defaultPicture.temporalDenoise
                    it.dotCrawl = defaultPicture.dotCrawl
                    it.chromaDenoise = defaultPicture.chromaDenoise
                }
            },
            check = platform.pictureCheck,
        )
        SwitchRow(
            label = "Remove station logos",
            detail = "A TV station's logo found by itself in every video as it plays and taken out of the picture. " +
                "A show can still be set otherwise under Station logo in the player's gear.",
            checked = settings.logoAuto,
            onChange = { c -> update { it.logoAuto = c } },
        )

        // Folders and shares with a picture of their own (set in the player's gear), nearest folder first.
        val folders = store.folderPictures().keys.sortedBy { it.source + "|" + it.folder }
        if (folders.isNotEmpty()) {
            Text("Folders with their own picture", fontSize = 18.sp, modifier = Modifier.padding(top = 12.dp))
            Text(
                "Videos in these start with the folder's picture instead of the default; a video changed in the " +
                    "gear keeps its own.",
                fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            folders.forEach { place ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        com.hawkynt.mediadroyd.library.FolderDefaults.label(place, store.sources),
                        fontSize = 16.sp,
                        modifier = Modifier.weight(1f),
                    )
                    androidx.compose.material3.TextButton(onClick = { store.saveFolderPicture(place, null) }) {
                        Text("Forget", fontSize = 16.sp)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        ScreenSettings(store)

        Spacer(Modifier.height(16.dp))
        Text("Languages", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = settings.subtitlesOn, onCheckedChange = { c -> update { it.subtitlesOn = c } })
            Spacer(Modifier.width(12.dp))
            Text("Subtitles on by default", fontSize = 18.sp)
        }
        if (offers(PlatformSetting.SUBTITLE_LOOK)) {
            Text("Subtitle size", fontSize = 18.sp)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.hawkynt.mediadroyd.player.SubtitleLook.Size.entries.forEach { size ->
                    FilterChip(
                        selected = settings.subtitleSize == size.name,
                        onClick = { update { it.subtitleSize = size.name } },
                        label = { Text(size.label, fontSize = 16.sp) },
                    )
                }
            }
            SwitchRow(
                label = "Subtitles raised",
                detail = "Above burned-in text at the bottom of the picture.",
                checked = settings.subtitleRaised,
                onChange = { c -> update { it.subtitleRaised = c } },
            )
            SwitchRow(
                label = "Dark box behind subtitles",
                detail = "Easier to read on bright pictures.",
                checked = settings.subtitleBox,
                onChange = { c -> update { it.subtitleBox = c } },
            )
        }
        if (offers(PlatformSetting.AUDIO_LANGUAGE)) {
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = settings.audioLanguage,
                onValueChange = { t -> update { it.audioLanguage = t.trim().lowercase() } },
                label = { Text("Preferred audio language (e.g. en, de)" ) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = settings.subtitleLanguage,
            onValueChange = { t -> update { it.subtitleLanguage = t.trim().lowercase() } },
            label = { Text("Preferred subtitle language (e.g. en)" ) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(16.dp))
        Text("Children", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text("Maximum age for the library", fontSize = 18.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(0, 6, 12, 16, 18).forEach { age ->
                FilterChip(
                    selected = settings.maxAgeYears == age,
                    onClick = { update { it.maxAgeYears = age } },
                    label = { Text(if (age == 0) "Off" else "$age+", fontSize = 16.sp) },
                )
            }
        }
        if (settings.maxAgeYears > 0) {
            SwitchRow(
                label = "Hide videos without an age rating",
                detail = if (settings.hideUnrated) {
                    "Only videos whose NFO gives an age at or below the limit are shown."
                } else {
                    "Videos whose NFO gives no age are shown; switch on to hide them as well."
                },
                checked = settings.hideUnrated,
                onChange = { c -> update { it.hideUnrated = c } },
            )
        }

        platform.preparations?.let {
            Spacer(Modifier.height(16.dp))
            PreparedSection(it)
        }
        Spacer(Modifier.height(16.dp))
        BackupSection(store, onRestored = onSourcesChanged)
        Spacer(Modifier.height(32.dp))
    }
}

/**
 * Back up and restore (#472): everything the app remembers — watched marks, resume points, folders, sources and
 * settings — into a file of the household's choosing, and back from one (StateStore.backup / restore). A restore
 * replaces what is here, so it asks first; [onRestored] runs after one, the library read again.
 */
@Composable
private fun BackupSection(store: StateStore, onRestored: () -> Unit) {
    val platform = LocalSettingsPlatform.current
    var said by remember { mutableStateOf<String?>(null) }
    var restoring by remember { mutableStateOf<String?>(null) }
    val save = platform.rememberBackupSaver { written ->
        said = when (written) {
            true -> "Backed up."
            false -> "The backup could not be written there."
            null -> null
        }
    }
    val open = platform.rememberBackupOpener { text ->
        if (text != null) restoring = text
    }
    Text("Back up and restore", fontSize = 22.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
    Text(
        "Watched marks, where each video stopped, folders, sources and settings in one file — for a new device or a " +
            "fresh install. Passwords of network sources are not in it.",
        fontSize = 16.sp,
    )
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = { save(BACKUP_NAME, store.backup()) }) { Text("Back up…", fontSize = 16.sp) }
        OutlinedButton(onClick = open) { Text("Restore…", fontSize = 16.sp) }
    }
    said?.let { Text(it, fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp)) }
    restoring?.let { text ->
        AlertDialog(
            onDismissRequest = { restoring = null },
            title = { Text("Restore this backup?") },
            text = { Text("It replaces the watched marks, resume points, folders and settings here.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        restoring = null
                        said = if (store.restore(text)) {
                            onRestored()
                            "Restored."
                        } else {
                            "That file is no backup of this app."
                        }
                    },
                ) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { restoring = null }) { Text("Cancel") } },
        )
    }
}

/** The name a backup is offered under. */
private const val BACKUP_NAME = "MediaDroyd backup.json"

/**
 * Even frames: where the screen cannot switch to the film's rate, how far the film may run faster or slower so every
 * frame stays on screen equally long, and which way.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EvenFrames(settings: Settings, update: ((Settings) -> Unit) -> Unit) {
    Text("Even frames", fontSize = 16.sp, modifier = Modifier.padding(top = 8.dp))
    Text(
        "Where the screen cannot switch, the film runs a little faster or slower so every frame stays " +
            "on screen equally long — 24 fps on 120 Hz, 30 or 20 fps on 60 Hz. The sound keeps its pitch.",
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(0 to "Off", 5 to "Slight, up to 5 %", 25 to "Strong, up to 25 %").forEach { (percent, label) ->
            FilterChip(
                selected = settings.judderLimitPercent == percent,
                onClick = { update { it.judderLimitPercent = percent } },
                label = { Text(label, fontSize = 16.sp) },
            )
        }
    }
    if (settings.judderLimitPercent > 0) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            com.hawkynt.mediadroyd.player.PlaybackMath.JudderDirection.entries.forEach { direction ->
                FilterChip(
                    selected = settings.judderDirection == direction.name,
                    onClick = { update { it.judderDirection = direction.name } },
                    label = { Text(direction.label, fontSize = 16.sp) },
                )
            }
        }
    }
}

/** How a video larger than 1080p is brought down before the picture filters work on it. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LargeVideo(settings: Settings, update: ((Settings) -> Unit) -> Unit) {
    Spacer(Modifier.height(8.dp))
    Text("Large video", fontSize = 18.sp)
    Text(
        "Before the picture filters work on a video larger than 1080p, it is brought down to fit 1920 × 1080 — " +
            "after the 3D eye and deinterlacing. Bilinear is quick; Bicubic, Lanczos and Area are sharper.",
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        com.hawkynt.mediadroyd.player.Downscaler.entries.forEach { method ->
            FilterChip(
                selected = settings.downscaler == method.name,
                onClick = { update { it.downscaler = method.name } },
                label = { Text(method.label, fontSize = 16.sp) },
            )
        }
    }
}

@Composable
private fun SwitchRow(label: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontSize = 18.sp)
            Text(detail, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/**
 * How far ahead decoded pictures are kept: the unit, the amount, and the other two units beside it for a 1080p film
 * at 25 fps on this device, whose memory allows at most [ceiling] bytes. Switching the unit keeps the amount the buffer comes to.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun DecodedBufferSetting(
    unit: DecodedBuffer.Unit,
    value: Float,
    ceiling: Long,
    onChange: (DecodedBuffer.Unit, Float) -> Unit,
) {
    val example = PictureSize(1920, 1080)
    val exampleRate = 25f
    val buffer = DecodedBuffer(unit, value)
    Text("Pictures kept ahead", fontSize = 18.sp)
    Text(
        "Decoded pictures waiting in memory, so a scene that decodes slowly still plays evenly. At most a quarter " +
            "of this device's memory; the built-in software decoder keeps up to 16 of them ready.",
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DecodedBuffer.Unit.entries.forEach { choice ->
            FilterChip(
                selected = unit == choice,
                onClick = {
                    val amount = when (choice) {
                        DecodedBuffer.Unit.SECONDS -> buffer.seconds(example, exampleRate, ceiling)
                        DecodedBuffer.Unit.MEGABYTES -> buffer.megabytes(example, exampleRate, ceiling)
                        DecodedBuffer.Unit.FRAMES -> buffer.frames(example, exampleRate, ceiling).toFloat()
                    }
                    onChange(choice, choice.rounded(amount))
                },
                label = { Text(choice.label, fontSize = 16.sp) },
            )
        }
    }
    SliderRow(
        label = unit.label,
        value = value.coerceIn(unit.range),
        range = unit.range,
        valueText = if (unit == DecodedBuffer.Unit.SECONDS) "%.1f s".format(value) else value.toInt().toString(),
        onValueChange = { onChange(unit, unit.rounded(it)) },
    )
    Text(
        "For a 1080p film at 25 fps: %d frames, %.0f MB, %.1f s".format(
            buffer.frames(example, exampleRate, ceiling),
            buffer.megabytes(example, exampleRate, ceiling),
            buffer.seconds(example, exampleRate, ceiling),
        ),
        fontSize = 14.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, fontSize = 18.sp, modifier = Modifier.width(120.dp))
        Slider(value = value, onValueChange = onValueChange, valueRange = range, modifier = Modifier.weight(1f))
        Text(valueText, fontSize = 16.sp, modifier = Modifier.width(64.dp))
    }
}

