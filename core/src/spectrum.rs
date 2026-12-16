//! Small spectrum analyzer for the on-screen EQ meters (Goertzel per band).

/// Band energies for a chunk of PCM16, log-spaced 120 Hz..6 kHz, each 0.0..=1.0.
/// `stride`/`offset` pick one channel out of interleaved audio
/// (stereo left: stride 2, offset 0; mono: stride 1, offset 0).
pub fn bands(samples: &[i16], sample_rate: u32, stride: usize, offset: usize, n_bands: usize) -> Vec<f32> {
    let stride = stride.max(1);
    let x: Vec<f32> = samples.iter().skip(offset).step_by(stride).map(|&s| s as f32 / 32768.0).collect();
    let n = x.len();
    if n < 32 || n_bands == 0 || sample_rate == 0 {
        return vec![0.0; n_bands];
    }
    let nyquist = sample_rate as f32 / 2.0;
    let lo = 120.0f32;
    let hi = 6000.0f32.min(nyquist * 0.9);
    (0..n_bands)
        .map(|b| {
            let f = if n_bands == 1 { (lo * hi).sqrt() } else { lo * (hi / lo).powf(b as f32 / (n_bands - 1) as f32) };
            let w = 2.0 * std::f32::consts::PI * f / sample_rate as f32;
            let coeff = 2.0 * w.cos();
            let (mut s1, mut s2) = (0.0f32, 0.0f32);
            for (i, &v) in x.iter().enumerate() {
                // Hann window reduces leakage between bands.
                let win = 0.5 - 0.5 * (2.0 * std::f32::consts::PI * i as f32 / (n - 1) as f32).cos();
                let s0 = v * win + coeff * s1 - s2;
                s2 = s1;
                s1 = s0;
            }
            let power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).max(0.0);
            let amp = power.sqrt() / (n as f32 / 4.0); // ~1.0 for a full-scale sine
            let db = 20.0 * amp.max(1e-6).log10();
            ((db + 60.0) / 60.0).clamp(0.0, 1.0) // -60 dB..0 dB -> 0..1
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::bands;

    fn sine(freq: f32, rate: u32, n: usize, amp: f32) -> Vec<i16> {
        (0..n)
            .map(|i| ((2.0 * std::f32::consts::PI * freq * i as f32 / rate as f32).sin() * amp * 32767.0) as i16)
            .collect()
    }

    #[test]
    fn silence_is_flat_zero() {
        assert!(bands(&[0; 1024], 16_000, 1, 0, 12).iter().all(|&b| b == 0.0));
    }

    #[test]
    fn tone_peaks_in_matching_band() {
        let b = bands(&sine(1000.0, 16_000, 1024, 0.5), 16_000, 1, 0, 12);
        let peak = b.iter().enumerate().max_by(|a, c| a.1.partial_cmp(c.1).unwrap()).unwrap().0;
        // Band centers: 120 * 50^(i/11); ~1000 Hz is band 6.
        assert!((5..=7).contains(&peak), "peak band {peak}: {b:?}");
        assert!(b[peak] > 0.7);
        assert!(b[0] < b[peak] - 0.3);
    }

    #[test]
    fn picks_one_stereo_channel() {
        // Tone at the center of band 4 of 8 (120 Hz * 50^(4/7)).
        let f = 120.0 * 50f32.powf(4.0 / 7.0);
        let mono = sine(f, 48_000, 2048, 0.5);
        let mut stereo = Vec::new();
        for s in &mono {
            stereo.push(*s); // left
            stereo.push(0); // right silent
        }
        let left = bands(&stereo, 48_000, 2, 0, 8);
        let right = bands(&stereo, 48_000, 2, 1, 8);
        assert!(left.iter().cloned().fold(0.0, f32::max) > 0.6);
        assert!(right.iter().all(|&v| v == 0.0));
    }
}
