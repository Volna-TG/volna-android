use jni::objects::{JByteArray, JClass, JIntArray};
use jni::sys::{jboolean, jint, jintArray, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use zeroize::Zeroize;

pub(super) const CHUNK_BYTES: usize = 16 * 1024;

#[no_mangle]
pub extern "system" fn Java_app_volna_NativeCrypto_transcodeBufferNative(
    mut env: JNIEnv,
    _: JClass,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    length: jint,
    plain: JByteArray,
) -> jboolean {
    if !(0..=CHUNK_BYTES as jint).contains(&length)
        || !matches!(env.get_array_length(&data), Ok(size) if size >= length)
        || (!plain.is_null() && !matches!(env.get_array_length(&plain), Ok(size) if size >= length))
    {
        if !env.exception_check().unwrap_or(true) {
            let _ = env.throw_new("java/lang/IllegalArgumentException", "Invalid transcode buffer");
        }
        return JNI_FALSE;
    }

    process(&mut env, decrypt, encrypt, data, length, |env, decoded| {
        if !plain.is_null() {
            let bytes = unsafe { std::slice::from_raw_parts(decoded.as_ptr().cast(), decoded.len()) };
            env.set_byte_array_region(&plain, 0, bytes).map_err(|_| "Plaintext copy failed")?;
        }
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_app_volna_NativeCrypto_transcodeFramesNative<'local>(
    mut env: JNIEnv<'local>,
    _: JClass<'local>,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray<'local>,
    length: jint,
    abridged: jboolean,
    remaining: jint,
    partial: jint,
    header: jint,
    mut index: JIntArray<'local>,
    complete: JIntArray<'local>,
) -> jintArray {
    if !(1..=CHUNK_BYTES as jint).contains(&length)
        || !(0..length).contains(&remaining)
        || !(0..=3).contains(&partial)
        || (remaining != 0 && partial != 0)
        || index.is_null() || complete.is_null()
        || !matches!(env.get_array_length(&data), Ok(size) if size >= length)
    {
        if !env.exception_check().unwrap_or(true) {
            let _ = env.throw_new("java/lang/IllegalArgumentException", "Invalid frame buffer");
        }
        return std::ptr::null_mut();
    }
    let cursor = super::framing::Cursor {
        abridged: abridged != JNI_FALSE,
        remaining: remaining as usize,
        partial: partial as usize,
        header: header as u32,
    };
    let success = process(&mut env, decrypt, encrypt, data, length,
        |env, decoded| cursor.write(env, decoded, &mut index, complete));
    if success == JNI_TRUE { index.into_raw() } else { std::ptr::null_mut() }
}

fn process<'local>(
    env: &mut JNIEnv<'local>,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    length: jint,
    capture: impl FnOnce(&mut JNIEnv<'local>, &[u8]) -> Result<(), &'static str>,
) -> jboolean {
    match length {
        0..=64 => transcode::<64>(env, decrypt, encrypt, data, length, capture),
        65..=256 => transcode::<256>(env, decrypt, encrypt, data, length, capture),
        257..=1024 => transcode::<1024>(env, decrypt, encrypt, data, length, capture),
        1025..=2048 => transcode::<2048>(env, decrypt, encrypt, data, length, capture),
        2049..=4096 => transcode::<4096>(env, decrypt, encrypt, data, length, capture),
        4097..=8192 => transcode::<8192>(env, decrypt, encrypt, data, length, capture),
        _ => transcode::<CHUNK_BYTES>(env, decrypt, encrypt, data, length, capture),
    }
}

fn transcode<'local, const CAPACITY: usize>(
    env: &mut JNIEnv<'local>,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    length: jint,
    capture: impl FnOnce(&mut JNIEnv<'local>, &[u8]) -> Result<(), &'static str>,
) -> jboolean {
    let mut scratch = [0i8; CAPACITY];
    let region = &mut scratch[..length as usize];
    let result = transcode_region(env, decrypt, encrypt, data, region, capture);
    clear(region);
    result
}

fn transcode_region<'local>(
    env: &mut JNIEnv<'local>,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    region: &mut [i8],
    capture: impl FnOnce(&mut JNIEnv<'local>, &[u8]) -> Result<(), &'static str>,
) -> jboolean {
    if env.get_byte_array_region(&data, 0, region).is_err() {
        return JNI_FALSE;
    }
    let bytes = super::bytes_mut(region);
    let result = super::apply_pair(decrypt, encrypt, bytes, |decoded| capture(env, decoded));
    if let Err(message) = result {
        if !env.exception_check().unwrap_or(true) {
            let _ = env.throw_new("java/lang/IllegalStateException", message);
        }
        return JNI_FALSE;
    }
    if env.set_byte_array_region(&data, 0, region).is_err() {
        return JNI_FALSE;
    }
    JNI_TRUE
}

fn clear(region: &mut [i8]) {
    let (prefix, words, tail) = unsafe { region.align_to_mut::<u64>() };
    prefix.zeroize();
    words.zeroize();
    tail.zeroize();
}

fn mask_payload(bytes: &mut [u8], mask: u32) {
    let repeated = u64::from(mask) | (u64::from(mask) << 32);
    let (words, tail) = bytes.as_chunks_mut::<8>();
    for word in words {
        *word = (u64::from_le_bytes(*word) ^ repeated).to_le_bytes();
    }
    for (byte, key) in tail.iter_mut().zip(repeated.to_le_bytes()) {
        *byte ^= key;
    }
}

#[no_mangle]
pub extern "system" fn Java_app_volna_NativeCrypto_copyMasked(
    mut env: JNIEnv,
    _: JClass,
    source: JByteArray,
    offset: jint,
    target: JByteArray,
    start: jint,
    length: jint,
    mask: jint,
) {
    if !(0..=8192).contains(&length) || offset < 0 || start < 0 ||
            source.is_null() || target.is_null() {
        let _ = env.throw_new("java/lang/IllegalArgumentException", "Invalid mask buffer");
        return;
    }
    match length {
        0..=1024 => copy_masked::<1024>(&env, source, offset, target, start, length, mask),
        1025..=2048 => copy_masked::<2048>(&env, source, offset, target, start, length, mask),
        2049..=4096 => copy_masked::<4096>(&env, source, offset, target, start, length, mask),
        _ => copy_masked::<8192>(&env, source, offset, target, start, length, mask),
    }
}

fn copy_masked<const CAPACITY: usize>(
    env: &JNIEnv,
    source: JByteArray,
    offset: jint,
    target: JByteArray,
    start: jint,
    length: jint,
    mask: jint,
) {
    let mut scratch = [0i8; CAPACITY];
    let region = &mut scratch[..length as usize];
    if env.get_byte_array_region(&source, offset, region).is_ok() {
        mask_payload(super::bytes_mut(region), mask as u32);
        let _ = env.set_byte_array_region(&target, start, region);
    }
    clear(region);
}

#[cfg(test)]
mod tests {
    #[test]
    fn mask_matches_bytewise_xor() {
        for size in (0..=128).chain([511, 512, 2047, 4096, 8191, 8192]) {
            let mask = [0x9a, 0x07, 0xe9, 0x12];
            let mut data = vec![33; size];
            super::mask_payload(&mut data, u32::from_le_bytes(mask));
            for (i, &v) in data.iter().enumerate() {
                assert_eq!(v, 33 ^ mask[i % 4]);
            }
        }
    }

    #[test]
    fn clear_preserves_adjacent_bytes_for_every_alignment() {
        for start in 0..8 {
            for length in (0..=128).chain([255, 1025, 4095, 8193, 16384]) {
                let mut data = vec![37; start + length + 8];
                super::clear(&mut data[start..start + length]);
                assert!(data[..start].iter().all(|v| *v == 37));
                assert!(data[start..start + length].iter().all(|v| *v == 0));
                assert!(data[start + length..].iter().all(|v| *v == 37));
            }
        }
    }
}
