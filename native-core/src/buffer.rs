use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jint, jlong, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use zeroize::Zeroize;

const CHUNK_BYTES: usize = 16 * 1024;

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

    match length {
        0..=64 => transcode::<64>(&mut env, decrypt, encrypt, data, length, plain),
        65..=256 => transcode::<256>(&mut env, decrypt, encrypt, data, length, plain),
        257..=1024 => transcode::<1024>(&mut env, decrypt, encrypt, data, length, plain),
        1025..=4096 => transcode::<4096>(&mut env, decrypt, encrypt, data, length, plain),
        4097..=8192 => transcode::<8192>(&mut env, decrypt, encrypt, data, length, plain),
        _ => transcode::<CHUNK_BYTES>(&mut env, decrypt, encrypt, data, length, plain),
    }
}

fn transcode<const CAPACITY: usize>(
    env: &mut JNIEnv,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    length: jint,
    plain: JByteArray,
) -> jboolean {
    let mut scratch = [0i8; CAPACITY];
    let region = &mut scratch[..length as usize];
    let result = transcode_region(env, decrypt, encrypt, data, region, plain);
    region.zeroize();
    result
}

fn transcode_region(
    env: &mut JNIEnv,
    decrypt: jlong,
    encrypt: jlong,
    data: JByteArray,
    region: &mut [i8],
    plain: JByteArray,
) -> jboolean {
    if env.get_byte_array_region(&data, 0, region).is_err() {
        return JNI_FALSE;
    }
    let bytes = unsafe { std::slice::from_raw_parts_mut(region.as_mut_ptr().cast(), region.len()) };
    let result = super::apply_pair(decrypt, encrypt, bytes, |decoded| {
        if !plain.is_null() {
            let java_bytes = unsafe { std::slice::from_raw_parts(decoded.as_ptr().cast(), decoded.len()) };
            env.set_byte_array_region(&plain, 0, java_bytes)
                .map_err(|_| "Plaintext copy failed")?;
        }
        Ok(())
    });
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
