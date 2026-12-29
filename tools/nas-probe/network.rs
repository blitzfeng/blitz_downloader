// 通过 EasyTier 的创建回调只为底层组网套接字选网，服从 Android 的 VPN 策略。
use easytier::socket_protector::{NativeSocketProtector, set_native_socket_protector};
use std::{io, sync::{Arc, atomic::{AtomicI32, Ordering}}};

#[link(name = "android")]
unsafe extern "C" {
    fn android_setsocknetwork(network: u64, fd: i32) -> i32;
}
static BOUND: AtomicI32 = AtomicI32::new(0);
static FAILURE: AtomicI32 = AtomicI32::new(0);
struct Physical(u64);
impl NativeSocketProtector for Physical {
    fn protect<'life0, 'async_trait>(&'life0 self, fd: u64)
        -> std::pin::Pin<Box<dyn std::future::Future<Output = io::Result<()>> + Send + 'async_trait>>
        where 'life0: 'async_trait, Self: 'async_trait {
        Box::pin(async move {
            if unsafe { android_setsocknetwork(self.0, fd as i32) } != 0 {
                let e = io::Error::last_os_error();
                FAILURE.store(e.raw_os_error().unwrap_or(1), Ordering::Relaxed);
                return Err(e);
            }
            BOUND.fetch_add(1, Ordering::Relaxed);
            Ok(())
        })
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_easytier_jni_EasyTierJNI_selectNetwork(
    _env: jni::JNIEnv, _class: jni::objects::JClass, handle: i64
) {
    set_native_socket_protector(if handle == 0 { None } else { Some(Arc::new(Physical(handle as u64))) });
    BOUND.store(0, Ordering::Relaxed);
    FAILURE.store(0, Ordering::Relaxed);
}
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_easytier_jni_EasyTierJNI_boundSockets(
    _env: jni::JNIEnv, _class: jni::objects::JClass
) -> i32 {
    let error = FAILURE.load(Ordering::Relaxed);
    if error == 0 { BOUND.load(Ordering::Relaxed) } else { -error }
}
