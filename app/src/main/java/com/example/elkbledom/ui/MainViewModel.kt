package com.example.elkbledom.ui

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.projection.MediaProjection
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.elkbledom.audio.AudioAnalyzer
import com.example.elkbledom.audio.ClapDetector
import com.example.elkbledom.audio.FrequencyData
import com.example.elkbledom.ble.BleManager
import com.example.elkbledom.ble.ConnectionState
import com.example.elkbledom.ble.ELKBledomProtocol
import com.example.elkbledom.ble.ProtocolVariant
import com.example.elkbledom.ble.LedPattern
import com.example.elkbledom.ble.ScannedDevice
import com.example.elkbledom.screen.ScreenAnalyzer
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class AudioMode { MIC, PLAYBACK }

/**
 * Selectable colour for each frequency band.
 * OFF means that band produces no output.
 * RGB values are 0–255 and mixed additively across bands.
 */
enum class SyncColor(val r: Int, val g: Int, val b: Int) {
    OFF     (0,   0,   0  ),
    RED     (255, 0,   0  ),
    ORANGE  (255, 90,  0  ),
    YELLOW  (255, 210, 0  ),
    GREEN   (0,   255, 0  ),
    CYAN    (0,   255, 220),
    BLUE    (0,   0,   255),
    VIOLET  (120, 0,   255),
    MAGENTA (255, 0,   180),
    PINK    (255, 60,  120),
    WHITE   (255, 255, 255),
}

data class UiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val scannedDevices: List<ScannedDevice> = emptyList(),
    val isPoweredOn: Boolean = true,
    val hue: Float = 0f,
    val saturation: Float = 1f,
    val colorValue: Float = 1f,
    val brightness: Int = 100,
    val selectedPattern: LedPattern = LedPattern.SOLID,
    val patternSpeedMs: Long = 200L,
    val isMusicSync: Boolean = false,
    val audioMode: AudioMode = AudioMode.MIC,
    val freqData: FrequencyData = FrequencyData(0f, 0f, 0f, false),
    val isPlaybackSupported: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
    val bassColor: SyncColor = SyncColor.RED,
    val midColor: SyncColor = SyncColor.GREEN,
    val highColor: SyncColor = SyncColor.BLUE,
    val isScreenSync: Boolean = false,
    val screenR: Int = 0,
    val screenG: Int = 0,
    val screenB: Int = 0,
    val isAmbilightSmooth: Boolean = false,
    val isDoubleClapEnabled: Boolean = false,
    val clapError: String? = null,
    val sleepTimerMinutesRemaining: Int? = null,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    val bleManager = BleManager(app)

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _projectionRequest = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val projectionRequest: SharedFlow<Unit> = _projectionRequest.asSharedFlow()

    private var lastDevice: BluetoothDevice? = null
    private val prefs = app.getSharedPreferences("elkbledom_prefs", Context.MODE_PRIVATE)
    private var mediaProjection: MediaProjection? = null
    private var connectJob: Job? = null
    private var reconnectJob: Job? = null
    private var musicSyncJob: Job? = null
    private var screenSyncJob: Job? = null
    private var patternJob: Job? = null
    private var clapJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var lastGestureUpdateAt = 0L

    // Delay read dynamically each iteration so typing a new value takes effect immediately
    private val holdMs get() = _ui.value.patternSpeedMs.coerceAtLeast(10L)
    private val fadeStepMs get() = _ui.value.patternSpeedMs.coerceAtLeast(10L)

    init {
        viewModelScope.launch {
            bleManager.connectionState.collect { state ->
                _ui.update { it.copy(connectionState = state) }
                if (state == ConnectionState.CONNECTED) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    if (_ui.value.selectedPattern == LedPattern.SOLID) {
                        applyCurrentColor()
                    } else {
                        startPatternLoop()
                    }
                } else if (state == ConnectionState.DISCONNECTED || state == ConnectionState.ERROR) {
                    scheduleReconnect()
                }
            }
        }
        viewModelScope.launch {
            bleManager.scannedDevices.collect { devices ->
                _ui.update { it.copy(scannedDevices = devices) }
            }
        }
    }

    // ── Scanning / Connection ─────────────────────────────────────────────────

    fun startScan() = bleManager.startScan()
    fun stopScan() = bleManager.stopScan()

    fun connectTo(device: BluetoothDevice) {
        lastDevice = device
        prefs.edit().putString("last_device_address", device.address).apply()
        connectJob?.cancel()
        connectJob = viewModelScope.launch { bleManager.connect(device) }
    }

    fun reconnectIfNeeded() {
        val state = _ui.value.connectionState
        if (state != ConnectionState.DISCONNECTED && state != ConnectionState.ERROR) return
        val device = lastDevice
            ?: prefs.getString("last_device_address", null)
                ?.let { bleManager.getDeviceByAddress(it) }
            ?: return
        lastDevice = device
        connectTo(device)
    }

    private fun scheduleReconnect() {
        if (lastDevice == null || reconnectJob?.isActive == true) return
        reconnectJob = viewModelScope.launch {
            // Retry gently while the app is open; do not start a competing scan.
            delay(1_500L)
            if (_ui.value.connectionState == ConnectionState.DISCONNECTED ||
                _ui.value.connectionState == ConnectionState.ERROR
            ) {
                lastDevice?.let { connectTo(it) }
            }
        }
    }

    fun disconnect() {
        lastDevice = null
        prefs.edit().remove("last_device_address").apply()
        stopPatternLoop()
        stopMusicSync()
        stopScreenSync()
        stopClapControl()
        cancelSleepTimer()
        bleManager.disconnect()
    }

    // ── Power ─────────────────────────────────────────────────────────────────

    fun togglePower() {
        val on = !_ui.value.isPoweredOn
        _ui.update { it.copy(isPoweredOn = on) }
        val variant = bleManager.protocolVariant.value
        send(if (on) ELKBledomProtocol.powerOn(variant) else ELKBledomProtocol.powerOff(variant))
    }

    // ── Brightness ────────────────────────────────────────────────────────────

    fun setBrightness(value: Int) {
        val safeValue = value.coerceIn(0, 100)
        _ui.update { it.copy(brightness = safeValue) }
        val variant = bleManager.protocolVariant.value
        val cmd = ELKBledomProtocol.setBrightness(safeValue, variant)
        if (cmd.isNotEmpty()) {
            send(cmd)
        }
        if (variant == ProtocolVariant.BJ_LED) {
            applyCurrentColor()
        }
    }

    // ── Static color ──────────────────────────────────────────────────────────

    fun setHueSaturation(hue: Float, saturation: Float) {
        _ui.update { it.copy(hue = hue, saturation = saturation) }
        applyCurrentColor()
    }

    fun setColorValue(value: Float) {
        _ui.update { it.copy(colorValue = value) }
        applyCurrentColor()
    }

    private fun applyCurrentColor() {
        if (_ui.value.isMusicSync || _ui.value.isScreenSync || _ui.value.selectedPattern != LedPattern.SOLID) return
        val s = _ui.value
        val (r, g, b) = hsvToRgb(s.hue, s.saturation, s.colorValue)
        val variant = bleManager.protocolVariant.value
        if (variant == ProtocolVariant.BJ_LED) {
            val factor = s.brightness / 100f
            send(ELKBledomProtocol.setColor((r * factor).toInt(), (g * factor).toInt(), (b * factor).toInt(), variant))
        } else {
            send(ELKBledomProtocol.setColor(r, g, b, variant))
        }
    }

    // ── Patterns ──────────────────────────────────────────────────────────────

    fun selectPattern(pattern: LedPattern) {
        _ui.update { it.copy(selectedPattern = pattern) }
        stopPatternLoop()
        if (pattern == LedPattern.SOLID) {
            applyCurrentColor()
        } else {
            startPatternLoop()
        }
    }

    fun setPatternSpeedMs(ms: Long) {
        _ui.update { it.copy(patternSpeedMs = ms.coerceIn(10L, 5000L)) }
    }

    private fun startPatternLoop() {
        patternJob?.cancel()
        val pattern = _ui.value.selectedPattern
        if (pattern == LedPattern.SOLID) return
        patternJob = viewModelScope.launch {
            when (pattern) {
                LedPattern.JUMP_RGB    -> runJump(RGB_3)
                LedPattern.JUMP_ALL    -> runJump(RGB_7)
                LedPattern.FADE_RGB    -> runFade(RGB_3)
                LedPattern.FADE_ALL    -> runFade(RGB_7)
                LedPattern.CROSSFADE_R -> runPulse(255, 0, 0)
                LedPattern.CROSSFADE_GB -> runFade(GB_2)
                LedPattern.CROSSFADE_BO -> runFade(BO_2)
                LedPattern.CROSSFADE_B -> runPulse(0, 0, 255)
                LedPattern.CROSSFADE_W -> runPulse(255, 255, 255)
                LedPattern.FLASH_RGB   -> runJump(FLASH_RGB_SEQ)
                LedPattern.FLASH_ALL   -> runJump(FLASH_ALL_SEQ)
                LedPattern.STROBE_W    -> runStrobe()
                LedPattern.FIRE        -> runFade(FIRE_SEQ)
                LedPattern.OCEAN       -> runFade(OCEAN_SEQ)
                LedPattern.AURORA      -> runFade(AURORA_SEQ)
                LedPattern.CANDLE      -> runPulse(255, 125, 38)
                LedPattern.SUNSET      -> runFade(SUNSET_SEQ)
                LedPattern.PARTY       -> runJump(RGB_7)
                LedPattern.POLICE      -> runJump(POLICE_SEQ)
                LedPattern.GALAXY      -> runFade(GALAXY_SEQ)
                LedPattern.RANDOM      -> runRandom()
                LedPattern.CYBERPUNK   -> runFade(CYBERPUNK_SEQ)
                LedPattern.STORM       -> runFade(STORM_SEQ)
                LedPattern.SOLID       -> { }
            }
        }
    }

    private fun stopPatternLoop() {
        patternJob?.cancel()
        patternJob = null
    }

    // Instantly jump to each color in sequence and hold
    private suspend fun runJump(colors: List<Triple<Int, Int, Int>>) {
        var idx = 0
        while (true) {
            val (r, g, b) = colors[idx % colors.size]
            val variant = bleManager.protocolVariant.value
            send(ELKBledomProtocol.setColor(r, g, b, variant))
            delay(holdMs)
            idx++
        }
    }

    // Smooth linear interpolation between consecutive colors in a loop
    private suspend fun runFade(colors: List<Triple<Int, Int, Int>>) {
        val steps = 50
        var fromIdx = 0
        while (true) {
            val toIdx = (fromIdx + 1) % colors.size
            val (r1, g1, b1) = colors[fromIdx]
            val (r2, g2, b2) = colors[toIdx]
            for (step in 0..steps) {
                val t = step.toFloat() / steps
                val variant = bleManager.protocolVariant.value
                send(ELKBledomProtocol.setColor(
                    (r1 + t * (r2 - r1)).toInt(),
                    (g1 + t * (g2 - g1)).toInt(),
                    (b1 + t * (b2 - b1)).toInt(),
                    variant
                ))
                delay(fadeStepMs)
            }
            fromIdx = toIdx
        }
    }

    // Fade a single color in from black and back out repeatedly
    private suspend fun runPulse(r: Int, g: Int, b: Int) {
        val steps = 50
        while (true) {
            for (step in 0..steps) {
                val t = step.toFloat() / steps
                val variant = bleManager.protocolVariant.value
                send(ELKBledomProtocol.setColor((r * t).toInt(), (g * t).toInt(), (b * t).toInt(), variant))
                delay(fadeStepMs)
            }
            for (step in steps downTo 0) {
                val t = step.toFloat() / steps
                val variant = bleManager.protocolVariant.value
                send(ELKBledomProtocol.setColor((r * t).toInt(), (g * t).toInt(), (b * t).toInt(), variant))
                delay(fadeStepMs)
            }
        }
    }

    private suspend fun runRandom() {
        while (true) {
            val r = kotlin.random.Random.nextInt(32, 256)
            val g = kotlin.random.Random.nextInt(32, 256)
            val b = kotlin.random.Random.nextInt(32, 256)
            send(ELKBledomProtocol.setColor(r, g, b, bleManager.protocolVariant.value))
            delay(holdMs)
        }
    }

    // White strobe: on/off at the configured delay
    private suspend fun runStrobe() {
        while (true) {
            val variant = bleManager.protocolVariant.value
            send(ELKBledomProtocol.setColor(255, 255, 255, variant))
            delay(holdMs)
            send(ELKBledomProtocol.setColor(0, 0, 0, variant))
            delay(holdMs)
        }
    }

    // ── Music sync ────────────────────────────────────────────────────────────

    fun setMusicSync(enabled: Boolean) {
        if (enabled && _ui.value.isDoubleClapEnabled) stopClapControl()
        if (enabled && _ui.value.isScreenSync) {
            stopScreenSync()
            _ui.update { it.copy(isScreenSync = false) }
        }
        _ui.update { it.copy(isMusicSync = enabled) }
        if (enabled) {
            stopPatternLoop()
            startMusicSync()
        } else {
            stopMusicSync()
            if (_ui.value.selectedPattern != LedPattern.SOLID) startPatternLoop()
        }
    }

    // ── Screen sync ───────────────────────────────────────────────────────────

    fun setScreenSync(enabled: Boolean) {
        if (enabled && _ui.value.isMusicSync) {
            stopMusicSync()
            _ui.update { it.copy(isMusicSync = false) }
        }
        _ui.update { it.copy(isScreenSync = enabled) }
        if (enabled) {
            stopPatternLoop()
            startScreenSync()
        } else {
            stopScreenSync()
            if (_ui.value.selectedPattern != LedPattern.SOLID) startPatternLoop()
        }
    }

    private fun startScreenSync() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val mp = mediaProjection
        if (mp == null) {
            _projectionRequest.tryEmit(Unit)
            return
        }
        screenSyncJob?.cancel()
        screenSyncJob = viewModelScope.launch {
            ScreenAnalyzer.stream(mp, getApplication()).collect { color ->
                val s = _ui.value
                val alpha = if (s.isAmbilightSmooth) 0.07f else 0.25f
                val r = (s.screenR + alpha * (color.r - s.screenR)).toInt()
                val g = (s.screenG + alpha * (color.g - s.screenG)).toInt()
                val b = (s.screenB + alpha * (color.b - s.screenB)).toInt()
                _ui.update { it.copy(screenR = r, screenG = g, screenB = b) }
                if (s.connectionState == ConnectionState.CONNECTED) {
                    val variant = bleManager.protocolVariant.value
                    if (variant == ProtocolVariant.BJ_LED) {
                        val factor = _ui.value.brightness / 100f
                        send(ELKBledomProtocol.setColor((r * factor).toInt(), (g * factor).toInt(), (b * factor).toInt(), variant))
                    } else {
                        send(ELKBledomProtocol.setColor(r, g, b, variant))
                    }
                }
            }
        }
    }

    private fun stopScreenSync() {
        screenSyncJob?.cancel()
        screenSyncJob = null
        _ui.update { it.copy(screenR = 0, screenG = 0, screenB = 0) }
    }

    fun setAudioMode(mode: AudioMode) {
        _ui.update { it.copy(audioMode = mode) }
        if (mode == AudioMode.PLAYBACK && mediaProjection == null) {
            _projectionRequest.tryEmit(Unit)
        } else if (_ui.value.isMusicSync) {
            restartMusicSync()
        }
    }

    fun setBassColor(color: SyncColor)       = _ui.update { it.copy(bassColor = color) }
    fun setMidColor(color: SyncColor)        = _ui.update { it.copy(midColor  = color) }
    fun setHighColor(color: SyncColor)       = _ui.update { it.copy(highColor = color) }
    fun setAmbilightSmooth(enabled: Boolean) = _ui.update { it.copy(isAmbilightSmooth = enabled) }

    fun dismissError() = _ui.update { it.copy(clapError = null) }

    fun onHandGesture(sample: HandControlSample) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastGestureUpdateAt < 100L) return
        lastGestureUpdateAt = now
        if (_ui.value.connectionState != ConnectionState.CONNECTED) return

        val old = _ui.value
        val brightness = sample.brightness.coerceIn(0, 100)
        val hue = sample.hue.coerceIn(0f, 360f)
        val brightnessChanged = kotlin.math.abs(old.brightness - brightness) >= 2
        val hueChanged = kotlin.math.abs(old.hue - hue) >= 2.5f
        _ui.update { it.copy(hue = hue, saturation = 1f, colorValue = 1f, brightness = brightness) }

        val variant = bleManager.protocolVariant.value
        val (r, g, b) = hsvToRgb(hue, 1f, 1f)
        if (variant == ProtocolVariant.BJ_LED) {
            // BJ_LED encodes brightness into RGB; send one combined update only when needed.
            if (brightnessChanged || hueChanged) {
                val factor = brightness / 100f
                send(ELKBledomProtocol.setColor((r * factor).toInt(), (g * factor).toInt(), (b * factor).toInt(), variant))
            }
        } else {
            if (brightnessChanged) send(ELKBledomProtocol.setBrightness(brightness, variant))
            if (hueChanged) send(ELKBledomProtocol.setColor(r, g, b, variant))
        }
    }

    fun setClapControl(enabled: Boolean) {
        if (!enabled) {
            stopClapControl()
            return
        }
        if (_ui.value.isMusicSync) {
            _ui.update { it.copy(clapError = "Turn off Music Sync before enabling double-clap control; both features need the microphone.") }
            return
        }
        stopClapControl()
        _ui.update { it.copy(isDoubleClapEnabled = true, clapError = null) }
        clapJob = viewModelScope.launch {
            try {
                ClapDetector.doubleClaps().collect { togglePower() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        isDoubleClapEnabled = false,
                        clapError = e.localizedMessage ?: "Microphone could not start. Check app permissions."
                    )
                }
            }
        }
    }

    private fun stopClapControl() {
        clapJob?.cancel()
        clapJob = null
        _ui.update { it.copy(isDoubleClapEnabled = false) }
    }

    fun startSleepTimer(minutes: Int) {
        cancelSleepTimer()
        val safeMinutes = minutes.coerceIn(1, 720)
        _ui.update { it.copy(sleepTimerMinutesRemaining = safeMinutes, clapError = null) }
        sleepTimerJob = viewModelScope.launch {
            repeat(safeMinutes) { remaining ->
                delay(60_000L)
                val left = safeMinutes - remaining - 1
                _ui.update { it.copy(sleepTimerMinutesRemaining = left) }
            }
            if (_ui.value.isPoweredOn) togglePower()
            _ui.update { it.copy(sleepTimerMinutesRemaining = null) }
            sleepTimerJob = null
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _ui.update { it.copy(sleepTimerMinutesRemaining = null) }
    }

    fun applyScene(scene: String) {
        val preset = when (scene) {
            "Cinematic" -> Triple(220f, 0.78f, 0.72f)
            "Vintage" -> Triple(34f, 0.52f, 0.85f)
            "Moody" -> Triple(265f, 0.72f, 0.48f)
            "Film" -> Triple(195f, 0.58f, 0.76f)
            "Warm" -> Triple(28f, 0.82f, 1f)
            "Cold" -> Triple(205f, 0.72f, 1f)
            "Ocean" -> Triple(195f, 1f, 0.85f)
            "Aurora" -> Triple(155f, 0.82f, 0.9f)
            "Sunset" -> Triple(12f, 0.95f, 1f)
            "Cyberpunk" -> Triple(292f, 0.95f, 0.9f)
            "Study" -> Triple(42f, 0.35f, 0.85f)
            "Relax" -> Triple(165f, 0.42f, 0.65f)
            "Party" -> Triple(310f, 1f, 1f)
            else -> Triple(0f, 1f, 1f)
        }
        selectPattern(LedPattern.SOLID)
        setHueSaturation(preset.first, preset.second)
        setColorValue(preset.third)
        setBrightness(if (scene == "Study" || scene == "Relax") 55 else 100)
    }

    fun onMediaProjection(mp: MediaProjection?, cancelled: Boolean = false) {
        mediaProjection?.stop()
        mediaProjection = mp
        when {
            mp == null && cancelled -> _ui.update { it.copy(audioMode = AudioMode.MIC, isScreenSync = false) }
            mp != null && _ui.value.isMusicSync -> restartMusicSync()
            mp != null && _ui.value.isScreenSync -> startScreenSync()
        }
    }

    fun releaseProjection() {
        stopScreenSync()
        _ui.update { it.copy(isScreenSync = false) }
        mediaProjection?.stop()
        mediaProjection = null
    }

    private fun startMusicSync() {
        musicSyncJob?.cancel()
        musicSyncJob = viewModelScope.launch {
            val flow = if (
                _ui.value.audioMode == AudioMode.PLAYBACK &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                mediaProjection != null
            ) {
                AudioAnalyzer.streamPlayback(mediaProjection!!)
            } else {
                AudioAnalyzer.streamMic()
            }

            var sr = 0f; var sg = 0f; var sb = 0f

            try {
                flow.collect { data ->
                    _ui.update { it.copy(freqData = data) }
                    if (_ui.value.connectionState == ConnectionState.CONNECTED) {
                        val s = _ui.value
                        val (br, bg, bb) = bandContrib(data.bass, s.bassColor)
                        val (mr, mg, mb) = bandContrib(data.mid,  s.midColor)
                        val (hr, hg, hb) = bandContrib(data.high, s.highColor)
                        val tr = (br + mr + hr).coerceIn(0, 255).toFloat()
                        val tg = (bg + mg + hg).coerceIn(0, 255).toFloat()
                        val tb = (bb + mb + hb).coerceIn(0, 255).toFloat()
                        val alpha = if (s.isAmbilightSmooth) 0.2f else 1f
                        sr += alpha * (tr - sr)
                        sg += alpha * (tg - sg)
                        sb += alpha * (tb - sb)
                        val variant = bleManager.protocolVariant.value
                        if (variant == ProtocolVariant.BJ_LED) {
                            val factor = s.brightness / 100f
                            send(ELKBledomProtocol.setColor((sr * factor).toInt(), (sg * factor).toInt(), (sb * factor).toInt(), variant))
                        } else {
                            send(ELKBledomProtocol.setColor(sr.toInt(), sg.toInt(), sb.toInt(), variant))
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // allow normal coroutine cancellation
            } catch (_: Exception) {
                // AudioRecord unavailable (e.g. no microphone on this TV)
                _ui.update { it.copy(isMusicSync = false) }
            }
        }
    }

    private fun stopMusicSync() {
        musicSyncJob?.cancel()
        musicSyncJob = null
        _ui.update { it.copy(freqData = FrequencyData(0f, 0f, 0f, false)) }
    }

    private fun restartMusicSync() { stopMusicSync(); startMusicSync() }

    private fun send(cmd: ByteArray) = bleManager.sendCommand(cmd)

    override fun onCleared() {
        super.onCleared()
        stopPatternLoop()
        stopMusicSync()
        stopScreenSync()
        stopClapControl()
        cancelSleepTimer()
        mediaProjection?.stop()
        bleManager.disconnect()
    }
}

/** Scale a SyncColor by [level] (0–1). Returns (0,0,0) when color is OFF. */
private fun bandContrib(level: Float, color: SyncColor): Triple<Int, Int, Int> {
    if (color == SyncColor.OFF) return Triple(0, 0, 0)
    return Triple(
        (color.r * level).toInt(),
        (color.g * level).toInt(),
        (color.b * level).toInt(),
    )
}

fun hsvToRgb(h: Float, s: Float, v: Float): Triple<Int, Int, Int> {
    val hh = ((h % 360f + 360f) % 360f) / 60f
    val i = hh.toInt()
    val ff = hh - i
    val p = (v * (1f - s) * 255f).toInt().coerceIn(0, 255)
    val q = (v * (1f - s * ff) * 255f).toInt().coerceIn(0, 255)
    val t = (v * (1f - s * (1f - ff)) * 255f).toInt().coerceIn(0, 255)
    val vv = (v * 255f).toInt().coerceIn(0, 255)
    return when (i % 6) {
        0 -> Triple(vv, t, p)
        1 -> Triple(q, vv, p)
        2 -> Triple(p, vv, t)
        3 -> Triple(p, q, vv)
        4 -> Triple(t, p, vv)
        else -> Triple(vv, p, q)
    }
}

// ── Pattern color tables ──────────────────────────────────────────────────────

private val RGB_3 = listOf(
    Triple(255, 0, 0),
    Triple(0, 255, 0),
    Triple(0, 0, 255),
)

private val RGB_7 = listOf(
    Triple(255, 0,   0),
    Triple(255, 128, 0),
    Triple(255, 255, 0),
    Triple(0,   255, 0),
    Triple(0,   255, 255),
    Triple(0,   0,   255),
    Triple(255, 0,   255),
)

private val GB_2 = listOf(
    Triple(0,255,0),
    Triple(0,0,255),
)

private val BO_2 = listOf(
    Triple(0,0,255),
    Triple(255,165,0),
)

private val FLASH_RGB_SEQ = listOf(
    Triple(255, 0, 0), Triple(0, 0, 0),
    Triple(0, 255, 0), Triple(0, 0, 0),
    Triple(0, 0, 255), Triple(0, 0, 0),
)

private val FLASH_ALL_SEQ = listOf(
    Triple(255, 0,   0),   Triple(0, 0, 0),
    Triple(255, 128, 0),   Triple(0, 0, 0),
    Triple(255, 255, 0),   Triple(0, 0, 0),
    Triple(0,   255, 0),   Triple(0, 0, 0),
    Triple(0,   255, 255), Triple(0, 0, 0),
    Triple(0,   0,   255), Triple(0, 0, 0),
    Triple(255, 0,   255), Triple(0, 0, 0),
)

private val FIRE_SEQ = listOf(Triple(70, 0, 0), Triple(180, 35, 0), Triple(255, 95, 8), Triple(255, 155, 28))
private val OCEAN_SEQ = listOf(Triple(0, 20, 90), Triple(0, 110, 190), Triple(0, 210, 220), Triple(5, 55, 130))
private val AURORA_SEQ = listOf(Triple(0, 35, 80), Triple(0, 190, 125), Triple(80, 55, 190), Triple(0, 115, 170))
private val SUNSET_SEQ = listOf(Triple(55, 15, 100), Triple(190, 45, 90), Triple(255, 115, 45), Triple(255, 185, 95))
private val POLICE_SEQ = listOf(Triple(255, 0, 0), Triple(0, 0, 0), Triple(0, 40, 255), Triple(0, 0, 0))
private val GALAXY_SEQ = listOf(Triple(15, 0, 65), Triple(95, 0, 155), Triple(190, 35, 210), Triple(20, 40, 145))
private val CYBERPUNK_SEQ = listOf(Triple(255, 0, 130), Triple(0, 220, 255), Triple(90, 0, 255), Triple(0, 30, 85))
private val STORM_SEQ = listOf(Triple(5, 10, 35), Triple(40, 65, 120), Triple(190, 205, 255), Triple(10, 20, 55))