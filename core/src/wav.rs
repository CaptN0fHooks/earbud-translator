//! Reads the WAV files Android's text-to-speech writes, and places the voice
//! in one ear.

use crate::audio::Ear;

#[derive(Debug, PartialEq)]
pub struct Wav {
    pub sample_rate: u32,
    /// Mono PCM16 (stereo input is mixed down).
    pub mono: Vec<i16>,
}

fn u16_at(b: &[u8], i: usize) -> Option<u16> {
    b.get(i..i + 2).map(|s| u16::from_le_bytes([s[0], s[1]]))
}

fn u32_at(b: &[u8], i: usize) -> Option<u32> {
    b.get(i..i + 4).map(|s| u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

/// Parse a 16-bit PCM WAV (mono or stereo).
pub fn parse(b: &[u8]) -> Result<Wav, String> {
    if b.len() < 12 || &b[0..4] != b"RIFF" || &b[8..12] != b"WAVE" {
        return Err("not a WAV file".into());
    }
    let mut pos = 12;
    let mut fmt: Option<(u16, u16, u32, u16)> = None; // (format, channels, rate, bits)
    while pos + 8 <= b.len() {
        let id = &b[pos..pos + 4];
        let size = u32_at(b, pos + 4).unwrap_or(0) as usize;
        let body = pos + 8;
        match id {
            b"fmt " => {
                let format = u16_at(b, body).ok_or("short fmt")?;
                let channels = u16_at(b, body + 2).ok_or("short fmt")?;
                let rate = u32_at(b, body + 4).ok_or("short fmt")?;
                let bits = u16_at(b, body + 14).ok_or("short fmt")?;
                fmt = Some((format, channels, rate, bits));
            }
            b"data" => {
                let (format, channels, rate, bits) = fmt.ok_or("data before fmt")?;
                // 1 = PCM, 0xFFFE = extensible (still PCM for TTS output).
                if format != 1 && format != 0xFFFE {
                    return Err(format!("unsupported WAV format {format}"));
                }
                if bits != 16 {
                    return Err(format!("unsupported bit depth {bits}"));
                }
                if channels == 0 || channels > 2 || rate == 0 {
                    return Err("bad channel count or sample rate".into());
                }
                // Streaming writers may leave the size as 0 or 0xFFFFFFFF: use the rest of the file.
                let end = if size == 0 || body + size > b.len() { b.len() } else { body + size };
                let data = &b[body..end];
                let samples: Vec<i16> = data
                    .chunks_exact(2)
                    .map(|c| i16::from_le_bytes([c[0], c[1]]))
                    .collect();
                let mono = if channels == 2 {
                    samples
                        .chunks_exact(2)
                        .map(|lr| ((lr[0] as i32 + lr[1] as i32) / 2) as i16)
                        .collect()
                } else {
                    samples
                };
                return Ok(Wav { sample_rate: rate, mono });
            }
            _ => {}
        }
        // Chunks are padded to an even size.
        pos = body + size + (size & 1);
        if size == 0 && id != b"data" && pos <= body {
            break;
        }
    }
    Err("no audio data in WAV".into())
}

/// Interleaved stereo with the voice only in the chosen ear.
pub fn pan_to_stereo(mono: &[i16], ear: Ear) -> Vec<i16> {
    let mut out = Vec::with_capacity(mono.len() * 2);
    for &s in mono {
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

#[cfg(test)]
pub(crate) fn make_wav(rate: u32, channels: u16, samples: &[i16]) -> Vec<u8> {
    let data_len = (samples.len() * 2) as u32;
    let mut v = Vec::new();
    v.extend_from_slice(b"RIFF");
    v.extend_from_slice(&(36 + data_len).to_le_bytes());
    v.extend_from_slice(b"WAVE");
    v.extend_from_slice(b"fmt ");
    v.extend_from_slice(&16u32.to_le_bytes());
    v.extend_from_slice(&1u16.to_le_bytes());
    v.extend_from_slice(&channels.to_le_bytes());
    v.extend_from_slice(&rate.to_le_bytes());
    v.extend_from_slice(&(rate * channels as u32 * 2).to_le_bytes());
    v.extend_from_slice(&(channels * 2).to_le_bytes());
    v.extend_from_slice(&16u16.to_le_bytes());
    v.extend_from_slice(b"data");
    v.extend_from_slice(&data_len.to_le_bytes());
    for s in samples {
        v.extend_from_slice(&s.to_le_bytes());
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_mono_tts_wav() {
        let w = parse(&make_wav(24_000, 1, &[1, -2, 300])).unwrap();
        assert_eq!(w, Wav { sample_rate: 24_000, mono: vec![1, -2, 300] });
    }

    #[test]
    fn mixes_stereo_down() {
        let w = parse(&make_wav(22_050, 2, &[100, 300, -50, -150])).unwrap();
        assert_eq!(w.mono, vec![200, -100]);
        assert_eq!(w.sample_rate, 22_050);
    }

    #[test]
    fn streaming_size_zero_uses_rest_of_file() {
        let mut b = make_wav(16_000, 1, &[5, 6, 7]);
        let data_size_at = b.len() - 6 - 4;
        b[data_size_at..data_size_at + 4].copy_from_slice(&0u32.to_le_bytes());
        assert_eq!(parse(&b).unwrap().mono, vec![5, 6, 7]);
    }

    #[test]
    fn skips_extra_chunks() {
        let mut b = make_wav(16_000, 1, &[9, 8]);
        // Insert a LIST chunk (odd size, padded) between fmt and data.
        let insert_at = 36;
        let extra = [b"LIST".as_slice(), &3u32.to_le_bytes(), b"abc\0"].concat();
        b.splice(insert_at..insert_at, extra);
        assert_eq!(parse(&b).unwrap().mono, vec![9, 8]);
    }

    #[test]
    fn rejects_garbage() {
        assert!(parse(b"hello").is_err());
        assert!(parse(&[0u8; 64]).is_err());
    }

    #[test]
    fn pans_to_one_ear() {
        assert_eq!(pan_to_stereo(&[7, 8], Ear::Left), vec![7, 0, 8, 0]);
        assert_eq!(pan_to_stereo(&[7, 8], Ear::Right), vec![0, 7, 0, 8]);
        assert_eq!(pan_to_stereo(&[7], Ear::Both), vec![7, 7]);
    }
}
