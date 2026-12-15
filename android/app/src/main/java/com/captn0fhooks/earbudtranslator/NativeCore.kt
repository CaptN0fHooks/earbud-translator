package com.captn0fhooks.earbudtranslator

/** Bridge to the Rust audio core (libearbud_core.so, built from /core). */
object NativeCore {
    const val LEFT = 0
    const val RIGHT = 1
    const val BOTH = 2

    init {
        System.loadLibrary("earbud_core")
    }

    @JvmStatic external fun version(): String

    /** Interleaved stereo PCM16 tone in one ear. */
    @JvmStatic external fun generateTone(freqHz: Int, durationMs: Int, sampleRate: Int, channel: Int): ShortArray

    /** Mic level, 0.0..1.0. */
    @JvmStatic external fun rmsLevel(samples: ShortArray): Float
}
