package com.imagevault.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class DedupeTest {

    private val abcSha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test
    fun sha256MatchesKnownVector() {
        assertEquals(abcSha, Hashing.sha256Hex("abc".toByteArray()))
    }

    @Test
    fun streamingAndByteArrayHashesAgree() {
        val data = ByteArray(200_000) { (it % 251).toByte() }
        assertEquals(Hashing.sha256Hex(data), Hashing.sha256Hex(ByteArrayInputStream(data)))
    }

    @Test
    fun identicalContentHasIdenticalHashDifferentContentDiffers() {
        assertEquals(Hashing.sha256Hex("same".toByteArray()), Hashing.sha256Hex("same".toByteArray()))
        assertFalse(Hashing.sha256Hex("a".toByteArray()) == Hashing.sha256Hex("b".toByteArray()))
    }

    @Test
    fun remoteKeyUsesDeviceShaAndExtension() {
        assertEquals("dev1/$abcSha.webp", Dedupe.remoteKey("dev1", abcSha, "webp"))
    }

    @Test
    fun shaValidation() {
        assertTrue(Dedupe.isValidSha256(abcSha))
        assertFalse(Dedupe.isValidSha256(abcSha.uppercase()))
        assertFalse(Dedupe.isValidSha256("abc"))
        assertFalse(Dedupe.isValidSha256(null))
    }

    @Test
    fun decideUploadsWhenNothingStored() {
        assertEquals(DedupeDecision.Upload, Dedupe.decide(null))
        assertEquals(DedupeDecision.Upload, Dedupe.decide(""))
    }

    @Test
    fun decideReusesExistingRemoteKey() {
        assertEquals(DedupeDecision.Duplicate("dev1/x.webp"), Dedupe.decide("dev1/x.webp"))
    }
}
