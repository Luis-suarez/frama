package io.github.luissuarez.frama.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppUpdaterTest {

    @Test
    fun formatByteSizeProducesReadableUnits() {
        assertEquals("512 B", formatByteSize(512L))
        assertEquals("256 KB", formatByteSize(256L * 1024L))
        assertEquals("14.4 MB", formatByteSize(15_120_409L))
    }

    @Test
    fun verifySha256HexAcceptsMatchingAndRejectsMissingTamperedOrMalformed() {
        val valid = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        assertTrue(hasValidSha256Hex(valid))
        assertFalse(hasValidSha256Hex(null))
        assertFalse(hasValidSha256Hex("   "))
        assertFalse(hasValidSha256Hex("too-short"))
        assertTrue(verifySha256Hex(valid, valid.uppercase()))
        assertFalse(verifySha256Hex(valid, null))
        assertFalse(verifySha256Hex(valid, "   "))
        assertFalse(verifySha256Hex(valid, "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"))
        assertFalse(verifySha256Hex(valid, "too-short"))
    }

    @Test
    fun isValidApkHeaderRecognizesZipMagicOnly() {
        assertTrue(isValidApkHeader(byteArrayOf(0x50, 0x4B, 0x03, 0x04)))
        assertFalse(isValidApkHeader(byteArrayOf(0x3C, 0x68, 0x74, 0x6D))) // "<htm" error page
        assertFalse(isValidApkHeader(byteArrayOf(0x50, 0x4B)))
    }
}
