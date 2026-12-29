package com.easytier.jni

object EasyTierJNI {
    init { System.loadLibrary("easytier_android_jni") }
    @JvmStatic external fun runNetworkInstance(config: String): Int
    @JvmStatic external fun deleteNetworkInstance(name: String): Int
    @JvmStatic external fun collectNetworkInfos(limit: Int): String?
    @JvmStatic external fun callJsonRpc(service: String, method: String, domain: String, payload: String): String?
    @JvmStatic external fun selectNetwork(handle: Long)
    @JvmStatic external fun boundSockets(): Int
}
