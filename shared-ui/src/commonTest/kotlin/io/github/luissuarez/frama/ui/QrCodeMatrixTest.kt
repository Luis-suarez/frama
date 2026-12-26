package io.github.luissuarez.frama.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QrCodeMatrixTest {

    @Test
    fun encodesStandardLanPairingUrlWithValidFinderPatternsAndSize() {
        val url = "http://192.168.1.10:45123/pair/a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6"
        val qr = QrCodeMatrix.encode(url)
        assertNotNull(qr)
        // 64 bytes -> Version 4 (33x33)
        assertEquals(33, qr.size)

        // Verify top-left, top-right, and bottom-left 7x7 finder cores and white separators.
        assertTrue(qr.isDark(0, 0))
        assertTrue(qr.isDark(3, 3))
        assertFalse(qr.isDark(1, 1))
        assertFalse(qr.isDark(7, 0))

        assertTrue(qr.isDark(qr.size - 1, 0))
        assertTrue(qr.isDark(qr.size - 4, 3))
        assertFalse(qr.isDark(qr.size - 8, 0))

        assertTrue(qr.isDark(0, qr.size - 1))
        assertTrue(qr.isDark(3, qr.size - 4))
        assertFalse(qr.isDark(0, qr.size - 8))

        // Mandatory dark module at (8, size - 8)
        assertTrue(qr.isDark(8, qr.size - 8))
    }

    @Test
    fun returnsNullGracefullyWhenPayloadExceedsVersion6Capacity() {
        val huge = "x".repeat(200)
        assertNull(QrCodeMatrix.encode(huge))
    }
}
