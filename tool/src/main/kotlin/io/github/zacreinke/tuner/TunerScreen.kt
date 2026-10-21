package io.github.zacreinke.tuner

import android.Manifest
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.audio.CaptureConfig
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.MicSource
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.asKotlinResult
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow

private const val TAG = "Tuner"

class TunerViewModel(private val audio: LightAudio) : LightViewModel<Unit>() {

    enum class Mic { Unknown, NeedsPermission, Listening, Error }

    private val _mic = MutableStateFlow(Mic.Unknown)
    val mic = _mic.asStateFlow()

    // Latest detection, or null when the frame was too quiet / had no clear pitch.
    private val _reading = MutableStateFlow<TunerMath.Reading?>(null)
    val reading = _reading.asStateFlow()

    /** Capture at the device's native rate so the mic path does no resampling. */
    private val sampleRate = audio.capabilities.sampleRate.takeIf { it > 0 } ?: FALLBACK_SAMPLE_RATE

    private var captureJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        refresh()
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        stop()
    }

    override fun onCleared() {
        super.onCleared()
        stop()
    }

    fun refresh() {
        viewModelScope.launch {
            val granted = checkPermission(Manifest.permission.RECORD_AUDIO).asKotlinResult
                .map { it.permissionResult == LightServiceMethod.GetPermission.Result.Granted }
                .getOrDefault(false)
            if (granted) {
                _mic.value = Mic.Listening
                start()
            } else if (_mic.value != Mic.Listening) {
                _mic.value = Mic.NeedsPermission
            }
        }
    }

    private fun start() {
        if (captureJob?.isActive == true) return
        captureJob = viewModelScope.launch {
            // Unprocessed bypasses the platform AGC / noise-suppression chain,
            // which otherwise colours the very signal we are measuring. Not every
            // device (nor the emulator) offers it, so fall back to the processed
            // mic before giving up.
            if (collectCapture(MicSource.Unprocessed)) return@launch
            if (collectCapture(MicSource.Mic)) return@launch
            _mic.value = Mic.Error
        }
    }

    private fun stop() {
        // Cancelling collection closes the capture flow, which stops the mic.
        captureJob?.cancel()
        captureJob = null
    }

    /**
     * Collects mic buffers from [micSource] until cancelled, publishing a reading
     * every [HOP] samples.
     *
     * @return false if capture could not start (or died) on this source, so the
     *   caller can try another one.
     */
    private suspend fun collectCapture(micSource: MicSource): Boolean {
        val detector = PitchDetector(sampleRate.toDouble())
        val window = FloatArray(WINDOW)     // sliding window of recent samples
        val recent = ArrayDeque<Double>()   // per-collection, no shared state
        var sinceLastDetect = 0
        var healthy = true

        val capture = audio.newCapture(
            CaptureConfig(sampleRate = sampleRate, bufferFrames = HOP, source = micSource),
        )

        capture.asFlow()
            .transform { samples ->
                // Buffer sizes are whatever the platform settles on, not
                // necessarily HOP, so accumulate rather than assume.
                appendSamples(window, samples)
                sinceLastDetect += samples.size
                if (sinceLastDetect < HOP) return@transform
                sinceLastDetect = 0

                val hz = detector.detect(window)
                if (hz == null) {
                    recent.clear()
                    emit(null)
                } else {
                    emit(TunerMath.analyze(smooth(recent, hz)))
                }
            }
            .flowOn(Dispatchers.Default)
            .catch { cause ->
                Log.e(TAG, "capture failed (source=$micSource)", cause)
                healthy = false
            }
            .collect { _reading.value = it }

        return healthy
    }

    /**
     * Slides [window] left and appends [samples] (scaled to -1..1) at the end.
     * The flow is conflated, so a slow frame drops buffers rather than lagging;
     * that splices the window, which costs at most one detection.
     */
    private fun appendSamples(window: FloatArray, samples: ShortArray) {
        val n = samples.size
        if (n >= window.size) {
            val start = n - window.size
            for (i in window.indices) window[i] = samples[start + i] / 32768f
            return
        }
        System.arraycopy(window, n, window, 0, window.size - n)
        val offset = window.size - n
        for (i in 0 until n) window[offset + i] = samples[i] / 32768f
    }

    /** Median of the last few detections — steadies the cents readout. The
     *  deque is owned by the calling collection, so there is no cross-thread sharing. */
    private fun smooth(recent: ArrayDeque<Double>, hz: Double): Double {
        recent.addLast(hz)
        while (recent.size > 3) recent.removeFirst()
        return recent.sorted()[recent.size / 2]
    }

    private companion object {
        /** ~85 ms analysis window at 48 kHz — accurate down to a low E. */
        const val WINDOW = 4096

        /** ~43 ms between detections at 48 kHz — snappy updates. */
        const val HOP = 2048

        /** Used only when the device reports no native rate. */
        const val FALLBACK_SAMPLE_RATE = 48_000
    }
}

@InitialScreen
class TunerScreen(private val sealedActivity: SealedLightActivity) :
    LightScreen<Unit, TunerViewModel>(sealedActivity) {

    override val viewModelClass: Class<TunerViewModel>
        get() = TunerViewModel::class.java

    override fun createViewModel() = TunerViewModel(DefaultLightAudio(sealedActivity))

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val mic by viewModel.mic.collectAsState()
        val reading by viewModel.reading.collectAsState()

        val permissionLauncher = rememberPermissionRequestLauncher(Manifest.permission.RECORD_AUDIO)

        LaunchedEffect(mic) {
            if (mic == TunerViewModel.Mic.NeedsPermission) {
                while (isActive && viewModel.mic.value == TunerViewModel.Mic.NeedsPermission) {
                    delay(700)
                    viewModel.refresh()
                }
            }
        }

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background)
                    .padding(vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                when (mic) {
                    TunerViewModel.Mic.Unknown -> LightText("Starting…", LightTextVariant.Copy, lighten = true)
                    TunerViewModel.Mic.NeedsPermission -> PermissionPrompt(
                        onAllow = { permissionLauncher?.launch() },
                    )
                    TunerViewModel.Mic.Error -> {
                        LightText("Microphone unavailable", LightTextVariant.Copy, lighten = true)
                        Spacer(Modifier.height(16.dp))
                        LinkText("Try again") { viewModel.refresh() }
                    }
                    TunerViewModel.Mic.Listening -> StrobeTuner(reading = reading)
                }
            }
        }
    }
}

/**
 * The strobe display. A background 60fps frame loop advances a scroll [phase]
 * for the bell-curve bar pattern; drift direction and (quadratic) speed come
 * from the current cents error. Within ±1 cent everything freezes and the
 * brackets snap white. On silence the last reading is held ~1.5s then fades to
 * the dimmed resting state.
 */
@Composable
private fun StrobeTuner(reading: TunerMath.Reading?) {
    val latest = rememberUpdatedState(reading)

    // Animated state, driven by the frame loop below.
    var phase by remember { mutableFloatStateOf(0f) }        // scroll offset, in bar-widths [0,1)
    var alpha by remember { mutableFloatStateOf(0f) }        // 1 = fully lit, 0 = resting
    var held by remember { mutableStateOf<TunerMath.Reading?>(null) }
    var lastFreshNs by remember { mutableLongStateOf(0L) }
    var prevNs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(Unit) {
        prevNs = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (prevNs == 0L) 0f else (now - prevNs) / 1_000_000_000f
                prevNs = now

                val fresh = latest.value
                if (fresh != null) {
                    // A note change resets the scroll cleanly (no bleed-over).
                    if (held?.displayNote != fresh.displayNote) phase = 0f
                    held = fresh
                    lastFreshNs = now
                    alpha = 1f
                } else {
                    val age = if (lastFreshNs == 0L) Float.MAX_VALUE else (now - lastFreshNs) / 1e9f
                    alpha = when {
                        age < 1.5f -> 1f                       // hold
                        age < 2.2f -> 1f - (age - 1.5f) / 0.7f // fade to resting
                        else -> 0f
                    }
                    if (alpha <= 0f) held = null
                }

                val r = held
                val locked = r != null && abs(r.cents) <= TunerMath.IN_TUNE_CENTS
                phase = if (locked) {
                    STROBE_CENTERED_PHASE      // snap so one bar sits tallest, dead center
                } else {
                    val velocity = if (r == null) 0f else driftBarsPerSecond(r.cents)
                    wrap01(phase + velocity * dt * alpha)
                }
            }
        }
    }

    val current = held
    val locked = current != null && abs(current.cents) <= TunerMath.IN_TUNE_CENTS
    val content = LightThemeTokens.colors.content
    val dim = LightThemeTokens.colors.contentSecondary

    // Brackets and the note share one glyph style; the note lives in a
    // FIXED-width box so the brackets never move when the letter width changes
    // (e.g. "E" vs "F#").
    val letterSize = 92.sp
    val letterRowHeight = 112.dp
    val letterBoxWidth = 148.dp
    val titleStyle = LightThemeTokens.typography.title
    val letterStyle = TextStyle(
        fontFamily = titleStyle.fontFamily,
        fontWeight = FontWeight.Bold,           // note letter: bold
        fontSize = letterSize,
    )
    val bracketStyle = TextStyle(
        fontFamily = titleStyle.fontFamily,
        fontWeight = FontWeight.Medium,         // brackets: medium, a touch larger
        fontSize = letterSize * 1.16f,
    )
    val bracketColor = if (locked) content else dim.copy(alpha = 0.5f)

    // --- Note letter framed by fixed-width brackets ---
    Box(modifier = Modifier.height(letterRowHeight), contentAlignment = Alignment.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("[", style = bracketStyle, color = bracketColor, maxLines = 1)
            Box(modifier = Modifier.width(letterBoxWidth), contentAlignment = Alignment.Center) {
                Text(
                    text = current?.noteName ?: "",
                    style = letterStyle,
                    color = content.copy(alpha = alpha),
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Text("]", style = bracketStyle, color = bracketColor, maxLines = 1)
        }
    }

    Spacer(Modifier.height(12.dp))

    StrobeBars(phase = phase, alpha = alpha, barColor = content, tickColor = dim)

    Spacer(Modifier.height(20.dp))

    // --- Status: the word stays screen-centered; the arrow/check lives in its
    // own equal-weight side slot so it never pushes the word off center ---
    val statusColor = (if (locked) content else dim).copy(alpha = maxOf(alpha, 0.4f))
    val showStatus = current != null && alpha >= 0.5f
    val word: String
    val leftIcon: String?
    val rightIcon: String?
    when {
        !showStatus -> { word = ""; leftIcon = null; rightIcon = null }
        locked -> { word = "in tune"; leftIcon = "✓"; rightIcon = null }
        current.cents < 0 -> { word = "flat"; leftIcon = null; rightIcon = "▸" }  // tighten →
        else -> { word = "sharp"; leftIcon = "◂"; rightIcon = null }                 // ← loosen
    }
    Box(modifier = Modifier.fillMaxWidth().height(44.dp), contentAlignment = Alignment.Center) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                if (leftIcon != null) {
                    LightText(
                        leftIcon,
                        LightTextVariant.Paragraph,
                        color = statusColor,
                        // Nudge arrows up slightly; the check mark stays on baseline.
                        modifier = Modifier.padding(end = 10.dp).offset(y = if (locked) 0.dp else (-2).dp),
                    )
                }
            }
            LightText(word, LightTextVariant.Paragraph, color = statusColor)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (rightIcon != null) {
                    LightText(
                        rightIcon,
                        LightTextVariant.Paragraph,
                        color = statusColor,
                        modifier = Modifier.padding(start = 10.dp).offset(y = (-2).dp),
                    )
                }
            }
        }
    }

}

private const val STROBE_BAR_COUNT = 23
/** Phase that lands a single bar exactly on center. The bell peaks at cx, which
 *  sits at bar-coordinate count/2; an odd count puts that half-integer on a bar
 *  (→ 0.5), an even count on a gap (→ 0). At the in-tune lock the scroll snaps
 *  here so one bar is tallest and perfectly centered. */
private val STROBE_CENTERED_PHASE = if (STROBE_BAR_COUNT % 2 == 0) 0f else 0.5f

/** Scrolling bell-curve bar pattern. Envelope is screen-centered; the bars
 *  translate through it, and [alpha] fades the bell down to a dim flat rest. */
@Composable
private fun StrobeBars(phase: Float, alpha: Float, barColor: Color, tickColor: Color) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(160.dp),
    ) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h * 0.42f

        val count = STROBE_BAR_COUNT   // fewer bars → a bit more spacing
        val sp = w / count
        val barW = sp * 0.50f          // slightly wider bars
        val sigma = w * 0.21f          // wider bell → bars reach toward the edges
        val restH = h * 0.08f
        val maxH = h * 0.82f
        val corner = CornerRadius(barW * 0.28f, barW * 0.28f)  // slightly rounded, not pill

        // Draw one extra bar on each side so the scroll wraps seamlessly.
        for (i in -1..count) {
            val x = (i + phase) * sp
            if (x < -sp || x > w + sp) continue
            // Smooth rounded bell (Gaussian): tall white center tapering to short
            // gray bars, fading to black at the edges when active.
            val d = (x - cx) / sigma
            val env = exp(-0.5f * d * d)
            val barH = restH + (maxH - restH) * env * alpha
            val lit = env * alpha
            // Active: brightness follows the bell (edges → black). Idle: a dim
            // uniform row at rest.
            val a = (0.95f * lit + 0.10f * (1f - alpha)).coerceIn(0f, 1f)
            drawRoundRect(
                color = barColor.copy(alpha = a),
                topLeft = Offset(x - barW / 2f, cy - barH / 2f),
                size = Size(barW, barH),
                cornerRadius = corner,
            )
        }

        // Fixed center reference tick, dropped a little below the bars, wider.
        val tickH = h * 0.095f
        val tickW = 5f
        drawRect(
            color = tickColor.copy(alpha = 0.5f),
            topLeft = Offset(cx - tickW / 2f, cy + maxH / 2f + 26f),
            size = Size(tickW, tickH),
        )
    }
}

@Composable
private fun PermissionPrompt(onAllow: () -> Unit) {
    LightText(
        text = "Tuner needs the microphone to hear your strings.",
        variant = LightTextVariant.Copy,
        align = TextAlign.Center,
        lighten = true,
        modifier = Modifier.padding(horizontal = 32.dp).padding(bottom = 24.dp),
    )
    LinkText("Allow microphone", variant = LightTextVariant.Heading, onClick = onAllow)
}

@Composable
private fun LinkText(
    text: String,
    variant: LightTextVariant = LightTextVariant.Copy,
    lighten: Boolean = false,
    onClick: () -> Unit,
) {
    LightText(
        text = text,
        variant = variant,
        underline = true,
        lighten = lighten,
        modifier = Modifier
            .clickable { onClick() }
            .padding(8.dp),
    )
}

/** Maps cents error to scroll speed (bars/second) with a steep curve: fast when
 *  well out of tune, dropping off hard as you approach, ~still near the lock. */
private fun driftBarsPerSecond(cents: Int): Float {
    val magnitude = abs(cents).coerceAtMost(50)
    val norm = magnitude / 50f
    val speed = norm.pow(2.4f) * MAX_DRIFT_BARS_PER_SEC
    // Flat (cents < 0) drifts right (+), sharp drifts left (-).
    return if (cents > 0) -speed else speed
}

private const val MAX_DRIFT_BARS_PER_SEC = 22f

private fun wrap01(x: Float): Float {
    var v = x % 1f
    if (v < 0f) v += 1f
    return v
}
