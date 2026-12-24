package com.blitz.core.cloud

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.security.MessageDigest

internal fun fixture(name: String) = File("../../docs/cloud-v1/$name.json").readBytes()

internal fun json(name: String = "catalog"): JsonObject =
    JsonParser.parseString(fixture(name).decodeToString()).asJsonObject

internal fun JsonObject.bytes() = toString().toByteArray()

internal fun markerFor(bytes: ByteArray): ByteArray {
    val marker = json("commit")
    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    marker.getAsJsonObject("catalog").apply {
        addProperty("size", bytes.size)
        addProperty("sha256", sha)
    }
    return marker.bytes()
}

internal fun marker(bytes: ByteArray = fixture("commit")) = CloudV1.readCommit("demo", "1-v1.json", bytes)
