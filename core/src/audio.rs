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
}
