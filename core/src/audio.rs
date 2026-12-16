//! Pure audio helpers (no JNI), unit-tested on the host.

use std::f32::consts::PI;

/// Which ear a sound should play in.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Ear {
    Left,
    Right,
    Both,
}

impl Ear {
    /// 0 = left, 1 = right, anything else = both.
    pub fn from_code(code: i32) -> Self {
        match code {
            0 => Ear::Left,
            1 => Ear::Right,
            _ => Ear::Both,
        }
    }
}

/// Interleaved stereo PCM16 sine tone (L, R, L, R, ...) in the chosen ear.
/// Short fades at both ends prevent clicks.
pub fn stereo_tone(freq_hz: f32, duration_ms: u32, sample_rate: u32, ear: Ear) -> Vec<i16> {
    let frames = (sample_rate as u64 * duration_ms as u64 / 1000) as usize;
    let fade = ((sample_rate as usize) / 100).min(frames / 2); // 10 ms
    let amplitude = 0.3 * i16::MAX as f32;
    let mut out = Vec::with_capacity(frames * 2);

    for i in 0..frames {
        let mut gain = 1.0f32;
        if fade > 0 {
            if i < fade {
                gain = i as f32 / fade as f32;
            } else if i >= frames - fade {
                gain = (frames - 1 - i) as f32 / fade as f32;
            }
        }
        let t = i as f32 / sample_rate as f32;
        let s = ((2.0 * PI * freq_hz * t).sin() * amplitude * gain) as i16;
        let (l, r) = match ear {
            Ear::Left => (s, 0),
            Ear::Right => (0, s),
            Ear::Both => (s, s),
        };
        out.push(l);
        out.push(r);
    }
    out
}

/// Root-mean-square level, normalized to 0.0..=1.0.
pub fn rms_level(samples: &[i16]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum: f64 = samples.iter().map(|&s| (s as f64) * (s as f64)).sum();
    ((sum / samples.len() as f64).sqrt() / i16::MAX as f64).min(1.0) as f32
}

/// Raise quiet speech so its peak is near full scale (gain capped at `max_gain`),
/// helping Whisper with soft or distant voices.
pub fn normalize(samples: &mut [f32], max_gain: f32) {
    let peak = samples.iter().fold(0.0f32, |m, &s| m.max(s.abs()));
    if peak <= 1e-6 {
        return;
    }
    let gain = (0.9 / peak).min(max_gain);
    if gain > 1.0 {
        samples.iter_mut().for_each(|s| *s *= gain);
    }
}

/// Apply `gain` to PCM16 with a soft limiter, so turning the volume up gets
/// louder without harsh clipping. Speech is first brought to a consistent
/// level (peak ≈ -1 dB) so every voice starts equally loud.
pub fn loud_voice(mono: &[i16], gain: f32) -> Vec<i16> {
    let peak = mono.iter().fold(0i32, |m, &s| m.max((s as i32).abs())) as f32 / 32768.0;
    let base = if peak > 1e-4 { (0.89 / peak).min(6.0) } else { 1.0 };
    let g = base * gain.clamp(0.0, 4.0);
    mono.iter()
        .map(|&s| {
            let x = s as f32 / 32768.0 * g;
            // Linear up to 0.8, then smoothly bend toward a ±0.98 ceiling.
            let y = if x.abs() <= 0.8 {
                x
            } else {
                x.signum() * (0.8 + 0.18 * ((x.abs() - 0.8) / 0.18).tanh())
            };
            (y * 32767.0) as i16
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn channels(pcm: &[i16]) -> (Vec<i16>, Vec<i16>) {
        let l = pcm.iter().step_by(2).copied().collect();
        let r = pcm.iter().skip(1).step_by(2).copied().collect();
        (l, r)
    }

    #[test]
    fn length_matches_duration() {
        let pcm = stereo_tone(880.0, 500, 48_000, Ear::Both);
        assert_eq!(pcm.len(), 24_000 * 2);
    }

    #[test]
    fn left_tone_is_silent_on_right() {
        let (l, r) = channels(&stereo_tone(880.0, 300, 48_000, Ear::Left));
        assert!(rms_level(&l) > 0.1);
        assert!(r.iter().all(|&s| s == 0));
    }

    #[test]
    fn right_tone_is_silent_on_left() {
        let (l, r) = channels(&stereo_tone(880.0, 300, 48_000, Ear::Right));
        assert!(l.iter().all(|&s| s == 0));
        assert!(rms_level(&r) > 0.1);
    }

    #[test]
    fn fades_start_and_end_near_zero() {
        let (l, _) = channels(&stereo_tone(880.0, 300, 48_000, Ear::Left));
        assert!(l.first().unwrap().abs() < 50);
        assert!(l.last().unwrap().abs() < 50);
    }

    #[test]
    fn rms_of_silence_is_zero() {
        assert_eq!(rms_level(&[0; 100]), 0.0);
        assert_eq!(rms_level(&[]), 0.0);
    }

    #[test]
    fn ear_codes() {
        assert_eq!(Ear::from_code(0), Ear::Left);
        assert_eq!(Ear::from_code(1), Ear::Right);
        assert_eq!(Ear::from_code(2), Ear::Both);
        assert_eq!(Ear::from_code(-5), Ear::Both);
    }

    #[test]
    fn normalize_boosts_quiet_audio_with_cap() {
        let mut v = vec![0.1, -0.05, 0.02];
        normalize(&mut v, 20.0);
        assert!((v[0] - 0.9).abs() < 1e-4);
        let mut q = vec![0.001, -0.001];
        normalize(&mut q, 8.0);
        assert!((q[0] - 0.008).abs() < 1e-6, "gain must be capped");
        let mut loud = vec![0.95];
        normalize(&mut loud, 8.0);
        assert_eq!(loud, vec![0.95], "never turns loud audio down");
    }

    #[test]
    fn loud_voice_levels_and_limits() {
        // Typical TTS level (peak ~ -10 dB). Very quiet input is boosted at most 6x on purpose,
        // so near-silence isn't amplified into hiss.
        let quiet: Vec<i16> = vec![10_000, -10_000, 5_000];
        let out = loud_voice(&quiet, 1.0);
        let peak = out.iter().map(|s| (*s as i32).abs()).max().unwrap();
        assert!(peak > 26_000 && peak < 30_000, "normalized to about -1 dB, got {peak}");

        let boosted = loud_voice(&quiet, 3.0);
        assert!(boosted.iter().all(|&s| s > i16::MIN + 10 && s < i16::MAX - 10), "limiter keeps it below clipping");
        let bpeak = boosted.iter().map(|s| (*s as i32).abs()).max().unwrap();
        assert!(bpeak > peak, "louder setting is louder");

        let half = loud_voice(&quiet, 0.5);
        let hpeak = half.iter().map(|s| (*s as i32).abs()).max().unwrap();
        assert!((hpeak as f32 / peak as f32 - 0.5).abs() < 0.05);
    }
}
