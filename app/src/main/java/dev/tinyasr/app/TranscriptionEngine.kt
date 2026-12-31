package dev.tinyasr.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class LangMode { AUTO, ENGLISH, AMHARIC }

data class TranscriptState(
    val committed: String = "",
    val partial: String = "",
    val status: String = "idle",
    val error: String? = null,
    val detectedLang: String? = null,
    val hasTranscript: Boolean = false,
)

/**
 * Owns the native TinyASR objects. All native calls happen on a single worker
 * thread ([worker]); audio chunks arrive from the capture thread and are queued
 * through [feedAudio].
 *
 * Language modes:
 *  - ENGLISH / AMHARIC: lazily load that model, then stream.
 *  - AUTO: load tinylid once, buffer the first ~3 s of audio, run
 *    tinylid_detect("en,am"), then load the matching model and replay the
 *    buffered audio through the new session. Falls back to English when LID is
 *    unavailable or inconclusive (probability < [LID_MIN_PROB]).
 */
class TranscriptionEngine(private val context: Context) {

    private val workerThread = HandlerThread("asr-worker").apply { start() }
    private val worker = Handler(workerThread.looper)

    private val _state = MutableStateFlow(TranscriptState())
    val state: StateFlow<TranscriptState> = _state

    /** Live mic input level, 0..1 (RMS normalized), for the UI meter. */
    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level

    private val recorder = AudioRecorder(
        context,
        onChunk = { pcm, n -> feedAudio(pcm, n) },
        onError = { msg -> postError(msg) },
    )

    // ---- native-side state (worker thread only) ----
    private var asrLoaded = false
    private var loadedModel: String? = null
    private var lidLoaded = false
    private var session: Long = 0
    private var committedText = StringBuilder()
    private var lidPcm = ArrayList<Short>() // raw 16 kHz PCM16 buffered for LID + replay
    private var autoMode = false
    private val listening = AtomicBoolean(false)

    private val modelDir = File(context.filesDir, "models")

    private fun assetPath(name: String) = File(modelDir, name).absolutePath

    private fun ensureExtracted(name: String) {
        val out = File(modelDir, name)
        if (out.exists() && out.length() > 0) return
        modelDir.mkdirs()
        context.assets.open("models/$name").use { input ->
            out.outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun setStatus(status: String, error: String? = null) {
        _state.value = _state.value.copy(status = status, error = error)
    }

    private fun postError(msg: String) {
        setStatus("error", msg)
        worker.post { stopInternal() }
    }

    // ---------------- public API ----------------

    /** Must be called after RECORD_AUDIO is granted. */
    fun start(mode: LangMode) {
        worker.post { startInternal(mode) }
    }

    fun stop() {
        worker.post { stopInternal() }
    }

    fun clearTranscript() {
        worker.post {
            committedText = StringBuilder()
            _state.value = _state.value.copy(committed = "", partial = "", hasTranscript = false)
        }
    }

    fun release() {
        worker.post {
            stopInternal()
            runCatching { TinyAsrNative.nativeFreeAsr() }
            runCatching { TinyAsrNative.nativeFreeLid() }
            asrLoaded = false
            lidLoaded = false
            workerThread.quitSafely()
        }
    }

    // ---------------- worker-side implementation ----------------

    private fun startInternal(mode: LangMode) {
        if (listening.get()) return
        try {
            TinyAsrNative // ensure the shared library loads before touching native state
        } catch (e: Throwable) {
            setStatus("error", "Native library failed to load: ${e.message}")
            return
        }
        listening.set(true)
        autoMode = mode == LangMode.AUTO
        committedText = StringBuilder()
        lidPcm.clear()
        _state.value = TranscriptState(status = "starting", detectedLang = null)

        try {
            when (mode) {
                LangMode.ENGLISH -> {
                    ensureModelLoaded(EN_MODEL, "en")
                    openSession("en")
                }
                LangMode.AMHARIC -> {
                    ensureModelLoaded(AM_MODEL, "am")
                    openSession("am")
                }
                LangMode.AUTO -> {
                    ensureLidLoaded()
                    if (!lidLoaded) {
                        // LID unavailable: fall back to English for the utterance.
                        _state.value = _state.value.copy(detectedLang = "en")
                        ensureModelLoaded(EN_MODEL, "en")
                        openSession("en")
                    }
                    // otherwise the session is deferred until detection completes
                }
            }
            recorder.start()
            if (!recorder.isRunning) {
                listening.set(false)
                setStatus("error", "Microphone could not be started")
                return
            }
            setStatus(if (autoMode && lidLoaded && session == 0L) "detecting" else "listening")
        } catch (e: Throwable) {
            listening.set(false)
            setStatus("error", e.message ?: e.javaClass.simpleName)
            runCatching { recorder.stop() }
        }
    }

    private fun feedAudio(pcm: ShortArray, n: Int) {
        if (!listening.get()) return
        // Snapshot: the recorder reuses its buffers, so the array must be copied
        // before handing it to the worker thread.
        val snapshot = pcm.copyOf(n)
        val rms = chunkRms(snapshot, n)
        _level.value = (rms / 0.25).coerceIn(0.0, 1.0).toFloat()
        applyGain(snapshot, n, rms)
        worker.post {
            if (!listening.get()) return@post
            try {
                if (session == 0L) {
                    if (autoMode && lidLoaded) {
                        for (i in 0 until n) lidPcm.add(snapshot[i])
                        if (lidPcm.size >= LID_DETECT_SAMPLES) detectAndOpenSession()
                    }
                    // explicit modes open their session synchronously in startInternal,
                    // so session == 0 here only happens in AUTO before detection.
                } else {
                    pushSession(snapshot, n)
                }
            } catch (e: Throwable) {
                postError("Native error: ${e.message}")
            }
        }
    }

    private fun chunkRms(pcm: ShortArray, n: Int): Double {
        var sum = 0.0
        for (i in 0 until n) {
            val v = pcm[i] / 32768.0
            sum += v * v
        }
        return kotlin.math.sqrt(sum / n)
    }

    /**
     * Auto-gain: boosts quiet chunks toward [TARGET_RMS] (max [MAX_GAIN]) so soft
     * speech crosses the Silero VAD threshold. Chunks below [NOISE_FLOOR] are
     * treated as silence and left alone to avoid amplifying the noise floor.
     */
    private fun applyGain(pcm: ShortArray, n: Int, rms: Double) {
        if (rms < NOISE_FLOOR || rms >= TARGET_RMS) return
        val gain = (TARGET_RMS / rms).coerceAtMost(MAX_GAIN)
        for (i in 0 until n) {
            pcm[i] = (pcm[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun detectAndOpenSession() {
        val shorts = lidPcm.toShortArray()
        val floats = FloatArray(shorts.size) { shorts[it] / 32768f }
        lidPcm.clear()
        val result = TinyAsrNative.nativeLidDetect(floats)
        val parts = result.split("|")
        val lang = parts.getOrNull(0)?.takeIf { it.isNotEmpty() }
        val prob = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
        val chosen = if (lang != null && prob >= LID_MIN_PROB) lang else "en"
        _state.value = _state.value.copy(detectedLang = chosen)
        when (chosen) {
            "am" -> ensureModelLoaded(AM_MODEL, "am")
            else -> ensureModelLoaded(EN_MODEL, "en")
        }
        openSession(chosen)
        setStatus("listening")
        // replay the buffered audio so the first words are not lost
        var off = 0
        while (off < shorts.size) {
            val len = minOf(CHUNK, shorts.size - off)
            pushSession(shorts.copyOfRange(off, off + len), len)
            off += len
        }
    }

    private fun ensureModelLoaded(modelAsset: String, langHint: String) {
        if (asrLoaded && loadedModel == modelAsset) return
        setStatus("loading_model")
        ensureExtracted(VAD_MODEL)
        ensureExtracted(modelAsset)
        TinyAsrNative.nativeFreeAsr()
        val threads = bigCoreCount()
        TinyAsrNative.nativeSetThreads(threads)
        val nLangs = TinyAsrNative.nativeLoadAsr(assetPath(modelAsset), assetPath(VAD_MODEL))
        loadedModel = modelAsset
        asrLoaded = true
        val langs = (0 until nLangs).map { TinyAsrNative.nativeAsrLang(it) }
        require(langHint in langs) {
            "Model $modelAsset has no language '$langHint' (has: ${langs.joinToString()})"
        }
    }

    private fun openSession(lang: String) {
        session = TinyAsrNative.nativeSessionNew(lang, BEAM, LOW_CPU)
    }

    private fun pushSession(pcm: ShortArray, n: Int) {
        val json = TinyAsrNative.nativeSessionPush(session, pcm, n)
        handleEvents(json)
    }

    /** Renders words honoring the "join" flag (no space before joined words). */
    private fun appendWords(sb: StringBuilder, words: JSONArray) {
        for (i in 0 until words.length()) {
            val word = words.getJSONObject(i)
            if (sb.isNotEmpty() && !word.optBoolean("join", false)) sb.append(' ')
            sb.append(word.optString("text", ""))
        }
    }

    private fun handleEvents(json: String) {
        if (json.isEmpty()) return
        val events = try {
            JSONArray(json)
        } catch (e: Exception) {
            return
        }
        var open = JSONArray()
        var tail = JSONArray()
        var hasPartial = false
        for (i in 0 until events.length()) {
            val ev = events.getJSONObject(i)
            when (ev.optString("type")) {
                "commit" -> {
                    val words = ev.optJSONArray("words") ?: continue
                    appendWords(committedText, words)
                }
                "replace" -> {
                    // tinypar paragraphing replaces all committed words (no .tpar shipped, rare)
                    committedText = StringBuilder()
                    val words = ev.optJSONArray("words") ?: continue
                    appendWords(committedText, words)
                }
                "partial" -> {
                    hasPartial = true
                    open = ev.optJSONArray("open") ?: JSONArray()
                    tail = ev.optJSONArray("tail") ?: JSONArray()
                }
            }
        }
        val sb = StringBuilder(committedText)
        if (hasPartial) {
            appendWords(sb, open)
            appendWords(sb, tail)
        }
        val full = sb.toString()
        val partial = if (hasPartial && full.length > committedText.length) {
            full.substring(committedText.length).trimStart()
        } else ""
        _state.value = _state.value.copy(
            committed = committedText.toString(),
            partial = partial,
            hasTranscript = committedText.isNotEmpty() || partial.isNotEmpty(),
        )
    }

    private fun stopInternal() {
        listening.set(false)
        recorder.stop()
        _level.value = 0f
        val s = session
        session = 0L
        if (s != 0L) {
            try {
                val json = TinyAsrNative.nativeSessionFinish(s)
                handleEvents(json)
            } catch (_: Throwable) {
                // finish errors are non-fatal
            } finally {
                runCatching { TinyAsrNative.nativeSessionFree(s) }
            }
        }
        _state.value = _state.value.copy(status = "idle", partial = "")
    }

    private fun ensureLidLoaded() {
        if (lidLoaded) return
        setStatus("loading_lid")
        ensureExtracted(VAD_MODEL)
        ensureExtracted(LID_MODEL)
        val n = TinyAsrNative.nativeLoadLid(assetPath(LID_MODEL), assetPath(VAD_MODEL))
        lidLoaded = n > 0
    }

    /** Number of cores in the fastest CPU cluster (cpu_capacity heuristic), capped at 4. */
    private fun bigCoreCount(): Int {
        return try {
            val caps = mutableListOf<Int>()
            for (i in 0..15) {
                val f = File("/sys/devices/system/cpu/cpu$i/cpu_capacity")
                if (!f.exists()) break
                caps.add(f.readText().trim().toIntOrNull() ?: 0)
            }
            if (caps.isEmpty()) return 2
            val max = caps.max()
            caps.count { it * 10 >= max * 9 }.coerceIn(1, 4)
        } catch (e: Exception) {
            2
        }
    }

    companion object {
        const val EN_MODEL = "en-es-it-pt.tzf"
        const val AM_MODEL = "am.tzf"
        const val VAD_MODEL = "silero_vad.onnx"
        const val LID_MODEL = "tinylid.bin"

        // speed-oriented decode settings (see README "Performance")
        private const val BEAM = 1
        private const val LOW_CPU = true

        private const val CHUNK = 2048
        private const val LID_DETECT_SAMPLES = 3 * AudioRecorder.SAMPLE_RATE // ~3 s of audio
        private const val LID_MIN_PROB = 0.5f

        // Auto-gain targets (linear amplitude, RMS of full-scale PCM)
        private const val TARGET_RMS = 0.08
        private const val MAX_GAIN = 8.0
        private const val NOISE_FLOOR = 0.002
    }
}
