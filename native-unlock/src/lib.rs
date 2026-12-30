#![no_std]
use jni_sys::{JNIEnv, jobject, jbyteArray};
use core::{panic::PanicInfo, slice};

#[panic_handler]
fn abort_on_panic(_: &PanicInfo) -> ! {
    extern "C" { fn abort() -> !; }
    unsafe { abort() }
}

// Kotlin owns and clears the arrays. Do not retain JVM references or keys.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_stoic_journal_NativeUnlock_derive(
    env: *mut JNIEnv, _: jobject, pass: jbyteArray, salt: jbyteArray, out: jbyteArray
) -> u8 {
    if pass.is_null() || salt.is_null() || out.is_null() { return 0; }
    let api = &(**env).v1_6;
    let len = api.GetArrayLength;
    let n = len(env, pass);
    if n <= 0 || len(env, salt) != 16 || len(env, out) != 32 { return 0; }
    let mut s = [0u8; 16];
    (api.GetByteArrayRegion)(env, salt, 0, 16, s.as_mut_ptr().cast());
    let p = (api.GetByteArrayElements)(env, pass, core::ptr::null_mut());
    if p.is_null() { return 0; }
    let mut result = [0u8; 32];
    pbkdf2::pbkdf2_hmac::<sha2::Sha256>(slice::from_raw_parts(p.cast(), n as usize), &s, 600_000, &mut result);
    (api.ReleaseByteArrayElements)(env, pass, p, jni_sys::JNI_ABORT);
    (api.SetByteArrayRegion)(env, out, 0, 32, result.as_ptr().cast());
    for v in &mut result { core::ptr::write_volatile(v, 0); }
    1
}
