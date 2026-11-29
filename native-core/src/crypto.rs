use aes::Aes256;
use ctr::cipher::{KeyIvInit, StreamCipher};
use sha2::{Digest, Sha256};

pub type Stream = ctr::Ctr128BE<Aes256>;

pub fn stream(key: &[u8], iv: &[u8]) -> Result<Stream, &'static str> {
    Stream::new_from_slices(key, iv).map_err(|_| "Invalid cipher parameters")
}

pub fn apply(cipher: &mut Stream, bytes: &mut [u8]) -> Result<(), &'static str> {
    cipher.try_apply_keystream(bytes).map_err(|_| "Cipher counter exhausted")
}

pub fn handshake(raw: &[u8], secret: &[u8]) -> Option<[i32; 3]> {
    if raw.len() != 64 || secret.len() != 16 { return None; }
    let mut digest = Sha256::new();
    digest.update(&raw[8..40]);
    digest.update(secret);
    let mut key = digest.finalize();
    let mut cipher = stream(&key, &raw[40..56]).ok()?;
    use zeroize::Zeroize;
    key.as_mut_slice().zeroize();
    let mut plain = [0u8; 64];
    plain.copy_from_slice(raw);
    apply(&mut cipher, &mut plain).ok()?;
    let tag = u32::from_le_bytes(plain[56..60].try_into().ok()?);
    if !matches!(tag, 0xefefefef | 0xeeeeeeee | 0xdddddddd) { plain.zeroize(); return None; }
    let dc = i16::from_le_bytes(plain[60..62].try_into().ok()?) as i32;
    plain.zeroize();
    let abs = dc.abs();
    if abs == 0 || abs > 1000 { return None; }
    Some([abs, i32::from(dc < 0), tag as i32])
}

#[cfg(test)]
mod tests {
    use super::{apply, handshake, stream};

    fn hex(value: &str) -> Vec<u8> {
        (0..value.len())
            .step_by(2)
            .map(|start| u8::from_str_radix(&value[start..start + 2], 16).unwrap())
            .collect()
    }

    #[test]
    fn aes256_ctr_matches_nist_vector_across_updates() {
        // NIST SP 800-38A F.5.5, first two blocks.
        let key = hex("603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4");
        let iv = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff");
        let mut bytes = hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51");
        let expected = hex("601ec313775789a5b7a7f504bbf3d228f443e3ca4d62b59aca84e990cacaf5c5");
        let mut cipher = stream(&key, &iv).unwrap();
        apply(&mut cipher, &mut []).unwrap();
        for chunk in bytes.chunks_mut(7) {
            apply(&mut cipher, chunk).unwrap();
        }
        assert_eq!(bytes, expected);
    }

    #[test]
    fn cipher_parameters_require_exact_lengths() {
        assert!(stream(&[0; 31], &[0; 16]).is_err());
        assert!(stream(&[0; 32], &[0; 15]).is_err());
    }

    #[test]
    fn parses_handshake_fields_and_rejects_invalid_values() {
        // Bytes 0..55 and secret 0..15 are fixed. The eight-byte tails were
        // encrypted independently with OpenSSL AES-256-CTR at stream offset 56.
        let mut raw = [0u8; 64];
        for (index, byte) in raw[..56].iter_mut().enumerate() {
            *byte = index as u8;
        }
        let secret: Vec<u8> = (0..16).collect();
        for (tail, expected) in [
            ("7fb7a7ada1f493db", Some([1000, 1, 0xddddddddu32 as i32])),
            ("4c84949eb80893db", Some([1, 0, 0xeeeeeeeeu32 as i32])),
            ("4d85959f510b93db", Some([1000, 0, 0xefefefefu32 as i32])),
            ("da3c4e62ba0893db", None), // Unsupported tag.
            ("7fb7a7adb90893db", None), // DC zero.
            ("4c84949eaef493db", None), // DC -1001.
        ] {
            raw[56..].copy_from_slice(&hex(tail));
            assert_eq!(handshake(&raw, &secret), expected, "fixture {tail}");
        }
        raw[56..].copy_from_slice(&hex("4c84949eb80893db"));
        assert_eq!(handshake(&raw[..63], &secret), None);
        assert_eq!(handshake(&raw, &secret[..15]), None);
    }
}
