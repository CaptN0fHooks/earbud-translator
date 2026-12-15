//! Earbud Translator audio core.
//!
//! Step 1/2 scope: generate stereo test tones routed to one ear, and measure
//! mic level. Later steps add voice activity detection, Whisper speech-to-text
//! with language detection, and per-ear routing of translated speech.

pub mod audio;

use jni::objects::{JClass, JShortArray};
use jni::sys::{jfloat, jint, jshortArray, jstring};
use jni::JNIEnv;

/// Kotlin: `NativeCore.version(): String`
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_version<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    let text = format!("earbud_core {}", env!("CARGO_PKG_VERSION"));
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Kotlin: `NativeCore.generateTone(freqHz, durationMs, sampleRate, channel): ShortArray`
/// Returns interleaved stereo PCM16. channel: 0 = left, 1 = right, 2 = both.
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_generateTone<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    freq_hz: jint,
    duration_ms: jint,
    sample_rate: jint,
    channel: jint,
) -> jshortArray {
    let ear = audio::Ear::from_code(channel);
    let pcm = audio::stereo_tone(
        freq_hz.max(1) as f32,
        duration_ms.max(0) as u32,
        sample_rate.max(8000) as u32,
        ear,
    );
    let arr = match env.new_short_array(pcm.len() as i32) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_short_array_region(&arr, 0, &pcm).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

/// Kotlin: `NativeCore.rmsLevel(samples: ShortArray): Float` — 0.0 (silent) to 1.0 (full scale).
#[no_mangle]
pub extern "system" fn Java_com_captn0fhooks_earbudtranslator_NativeCore_rmsLevel<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JShortArray<'local>,
) -> jfloat {
    let len = match env.get_array_length(&samples) {
        Ok(n) if n > 0 => n as usize,
        _ => return 0.0,
    };
    let mut buf = vec![0i16; len];
    if env.get_short_array_region(&samples, 0, &mut buf).is_err() {
        return 0.0;
    }
    audio::rms_level(&buf)
}
