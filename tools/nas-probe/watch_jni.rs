// 只读查询，不提供从应用层强制切换网络策略的入口。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_blitz_core_nas_LoopbackPolicy_nativeStatus(
    _env: jni::JNIEnv, _class: jni::objects::JClass,
) -> i32 {
    easytier::watch_loopback::status()
}
