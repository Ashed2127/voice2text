package dev.tinyasr.app

/** Loads libtinyasr_android.so and exposes the TinyASR C API (include/tinyasr.h, include/tinylid.h). */
object TinyAsrNative {
    init {
        System.loadLibrary("tinyasr_android")
    }

    // ---- shared settings ----

    /**
     * Sets the thread count used by the next tinyasr_load / tinylid_load and by
     * already-loaded objects (tinyasr_set_threads / tinylid_set_threads).
     * Call before loading models; the value is also stored for later loads.
     */
    external fun nativeSetThreads(threads: Int)

    // ---- VAD / LID ----

    /** Loads tinylid.bin plus the Silero VAD bytes it needs. Returns number of LID languages, or -1 on failure. */
    external fun nativeLoadLid(lidPath: String, vadPath: String): Int

    external fun nativeFreeLid()

    /**
     * Runs tinylid_detect restricted to candidates "en,am" on 16 kHz mono float PCM in [-1,1].
     * Returns "lang|probability" (e.g. "en|0.93"), or "" when there is no speech / no match.
     */
    external fun nativeLidDetect(pcm: FloatArray): String

    // ---- ASR models ----

    /**
     * Loads an ASR .tzf plus the Silero VAD file via tinyasr_load_file.
     * Any previously loaded model is freed first; all its sessions must be freed already.
     * Returns the number of languages the model supports. Throws on failure.
     */
    external fun nativeLoadAsr(asrPath: String, vadPath: String): Int

    external fun nativeFreeAsr()

    external fun nativeAsrLang(i: Int): String

    // ---- sessions ----

    /**
     * Creates a tinyasr_session for exactly one language code. Returns an opaque session handle.
     * beam: 0 = library default (4), 1 = greedy. lowCpu: non-zero for low_cpu mode.
     */
    external fun nativeSessionNew(lang: String, beam: Int, lowCpu: Boolean): Long

    /** Pushes n samples of 16 kHz mono PCM16; returns the JSON events string ("" when none). */
    external fun nativeSessionPush(session: Long, pcm: ShortArray, n: Int): String

    /** Ends the session; returns the final JSON events string. */
    external fun nativeSessionFinish(session: Long): String

    external fun nativeSessionFree(session: Long)
}
