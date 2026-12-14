package com.imagevault.sync

import java.io.InputStream
import java.security.MessageDigest

/** Pure helpers (no Android imports) for SHA-256 based deduplication. */
object Hashing {
    fun sha256Hex(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return toHex(digest.digest())
    }

    fun sha256Hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }
}

sealed class DedupeDecision {
    /** An identical original was already stored under [remoteKey]; do not upload again. */
    data class Duplicate(val remoteKey: String) : DedupeDecision()

    data object Upload : DedupeDecision()
}

object Dedupe {
    private val SHA = Regex("^[0-9a-f]{64}$")

    fun isValidSha256(value: String?): Boolean = value != null && SHA.matches(value)

    /** Same layout the Worker enforces: `<deviceId>/<sha256>.<ext>`. */
    fun remoteKey(deviceId: String, sha256: String, ext: String): String = "$deviceId/$sha256.$ext"

    /** [existingRemoteKey] is the key of an already-uploaded row with the same SHA-256, if any. */
    fun decide(existingRemoteKey: String?): DedupeDecision =
        if (existingRemoteKey.isNullOrEmpty()) DedupeDecision.Upload else DedupeDecision.Duplicate(existingRemoteKey)
}
