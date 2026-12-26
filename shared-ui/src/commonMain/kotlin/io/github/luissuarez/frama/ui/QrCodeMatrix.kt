package io.github.luissuarez.frama.ui

/**
 * Pure Kotlin, zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..6).
 * Capacity up to 134 UTF-8 bytes — ideal for LAN pairing URLs (e.g. `http://192.168.1.10:45123/pair/<token>`).
 */
data class QrCodeMatrix(
    val size: Int,
    private val modules: BooleanArray,
) {
    fun isDark(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        // (version, totalCodewords, eccCodewordsPerBlock, numBlocks, dataCodewordsCapacity)
        private val VERSION_SPECS = listOf(
            VersionSpec(1, 26, 7, 1, 19, emptyList()),
            VersionSpec(2, 44, 10, 1, 34, listOf(6, 18)),
            VersionSpec(3, 70, 15, 1, 55, listOf(6, 22)),
            VersionSpec(4, 100, 20, 1, 80, listOf(6, 26)),
            VersionSpec(5, 134, 26, 1, 108, listOf(6, 30)),
            VersionSpec(6, 172, 18, 2, 136, listOf(6, 34)),
        )

        fun encode(text: String): QrCodeMatrix? {
            val bytes = text.encodeToByteArray()
            val spec = VERSION_SPECS.firstOrNull { bytes.size + 2 <= it.dataCapacity } ?: return null
            val size = spec.version * 4 + 17

            val dataBits = BitBuffer()
            // Mode indicator: Byte mode = 0100
            dataBits.append(0b0100, 4)
            // Character count indicator (8 bits for versions 1..9)
            dataBits.append(bytes.size, 8)
            for (b in bytes) {
                dataBits.append(b.toInt() and 0xFF, 8)
            }
            val capacityBits = spec.dataCapacity * 8
            val terminator = minOf(4, capacityBits - dataBits.length)
            dataBits.append(0, terminator)
            while (dataBits.length % 8 != 0) {
                dataBits.append(0, 1)
            }
            var padIdx = 0
            while (dataBits.length < capacityBits) {
                dataBits.append(if (padIdx % 2 == 0) 0xEC else 0x11, 8)
                padIdx += 1
            }

            val dataCodewords = dataBits.toByteArray()
            val allCodewords = interleaveBlocks(dataCodewords, spec)

            val base = BooleanArray(size * size)
            val isFunction = BooleanArray(size * size)

            drawFinder(base, isFunction, size, 0, 0)
            drawFinder(base, isFunction, size, size - 7, 0)
            drawFinder(base, isFunction, size, 0, size - 7)
            drawAlignmentPatterns(base, isFunction, size, spec.alignmentCenters)
            drawTimingPatterns(base, isFunction, size)
            // Dark module always present at (8, 4*version + 9)
            setFunction(base, isFunction, size, 8, size - 8, true)
            reserveFormatAreas(isFunction, size)
            placeDataBits(base, isFunction, size, allCodewords)

            // Evaluate mask patterns 0..7 and select lowest penalty score.
            var bestMask = 0
            var bestScore = Int.MAX_VALUE
            var bestModules = base
            for (mask in 0..7) {
                val candidate = applyMask(base, isFunction, size, mask)
                drawFormatBits(candidate, size, mask)
                val score = penaltyScore(candidate, size)
                if (score < bestScore) {
                    bestScore = score
                    bestMask = mask
                    bestModules = candidate
                }
            }
            drawFormatBits(bestModules, size, bestMask)
            return QrCodeMatrix(size = size, modules = bestModules)
        }

        private fun setFunction(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            x: Int,
            y: Int,
            dark: Boolean,
        ) {
            if (x in 0 until size && y in 0 until size) {
                modules[y * size + x] = dark
                isFunction[y * size + x] = true
            }
        }

        private fun drawFinder(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            ox: Int,
            oy: Int,
        ) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val x = ox + dx
                    val y = oy + dy
                    if (x !in 0 until size || y !in 0 until size) continue
                    val dist = maxOf(kotlin.math.abs(dx - 3), kotlin.math.abs(dy - 3))
                    val dark = dist != 2 && dist != 4
                    setFunction(modules, isFunction, size, x, y, dark)
                }
            }
        }

        private fun drawAlignmentPatterns(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            centers: List<Int>,
        ) {
            if (centers.isEmpty()) return
            for (cy in centers) {
                for (cx in centers) {
                    val overlapsFinder =
                        (cx <= 8 && cy <= 8) || (cx >= size - 9 && cy <= 8) || (cx <= 8 && cy >= size - 9)
                    if (overlapsFinder) continue
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunction(modules, isFunction, size, cx + dx, cy + dy, dist != 1)
                        }
                    }
                }
            }
        }

        private fun drawTimingPatterns(modules: BooleanArray, isFunction: BooleanArray, size: Int) {
            for (i in 8 until size - 8) {
                val dark = i % 2 == 0
                if (!isFunction[6 * size + i]) setFunction(modules, isFunction, size, i, 6, dark)
                if (!isFunction[i * size + 6]) setFunction(modules, isFunction, size, 6, i, dark)
            }
        }

        private fun reserveFormatAreas(isFunction: BooleanArray, size: Int) {
            for (i in 0..8) {
                if (i != 6) {
                    isFunction[8 * size + i] = true
                    isFunction[i * size + 8] = true
                }
            }
            for (i in size - 8 until size) {
                isFunction[8 * size + i] = true
                isFunction[i * size + 8] = true
            }
        }

        private fun placeDataBits(
            modules: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            codewords: ByteArray,
        ) {
            var bitIdx = 0
            val totalBits = codewords.size * 8
            var upward = true
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) {
                    val y = if (upward) size - 1 - vert else vert
                    for (dx in 0..1) {
                        val x = right - dx
                        if (!isFunction[y * size + x]) {
                            val dark = if (bitIdx < totalBits) {
                                ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                            } else {
                                false
                            }
                            modules[y * size + x] = dark
                            bitIdx += 1
                        }
                    }
                }
                upward = !upward
                right -= 2
            }
        }

        private fun applyMask(
            base: BooleanArray,
            isFunction: BooleanArray,
            size: Int,
            mask: Int,
        ): BooleanArray {
            val out = base.copyOf()
            for (y in 0 until size) {
                for (x in 0 until size) {
                    if (isFunction[y * size + x]) continue
                    val invert = when (mask) {
                        0 -> (x + y) % 2 == 0
                        1 -> y % 2 == 0
                        2 -> x % 3 == 0
                        3 -> (x + y) % 3 == 0
                        4 -> ((y / 2) + (x / 3)) % 2 == 0
                        5 -> (x * y) % 2 + (x * y) % 3 == 0
                        6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                        else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    }
                    if (invert) out[y * size + x] = !out[y * size + x]
                }
            }
            return out
        }

        private fun drawFormatBits(modules: BooleanArray, size: Int, mask: Int) {
            // ECC Level L format indicator = 01
            val data = (0b01 shl 3) or (mask and 0b111)
            var rem = data
            repeat(10) {
                rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
            }
            val bits = ((data shl 10) or rem) xor 0x5412

            for (i in 0..5) modules[i * size + 8] = ((bits ushr i) and 1) != 0
            modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
            modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
            modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
            for (i in 9..14) modules[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0

            for (i in 0..7) modules[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
            for (i in 8..14) modules[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
        }

        private fun penaltyScore(modules: BooleanArray, size: Int): Int {
            var score = 0
            for (y in 0 until size) {
                var runColor = modules[y * size]
                var runLen = 1
                for (x in 1 until size) {
                    val c = modules[y * size + x]
                    if (c == runColor) {
                        runLen += 1
                    } else {
                        if (runLen >= 5) score += 3 + (runLen - 5)
                        runColor = c
                        runLen = 1
                    }
                }
                if (runLen >= 5) score += 3 + (runLen - 5)
            }
            for (x in 0 until size) {
                var runColor = modules[x]
                var runLen = 1
                for (y in 1 until size) {
                    val c = modules[y * size + x]
                    if (c == runColor) {
                        runLen += 1
                    } else {
                        if (runLen >= 5) score += 3 + (runLen - 5)
                        runColor = c
                        runLen = 1
                    }
                }
                if (runLen >= 5) score += 3 + (runLen - 5)
            }
            for (y in 0 until size - 1) {
                for (x in 0 until size - 1) {
                    val c = modules[y * size + x]
                    if (c == modules[y * size + x + 1] &&
                        c == modules[(y + 1) * size + x] &&
                        c == modules[(y + 1) * size + x + 1]
                    ) {
                        score += 3
                    }
                }
            }
            return score
        }

        private fun interleaveBlocks(data: ByteArray, spec: VersionSpec): ByteArray {
            val blockDataSize = spec.dataCapacity / spec.numBlocks
            val dataBlocks = Array(spec.numBlocks) { i ->
                data.copyOfRange(i * blockDataSize, (i + 1) * blockDataSize)
            }
            val gen = reedSolomonGenerator(spec.eccPerBlock)
            val eccBlocks = Array(spec.numBlocks) { i ->
                reedSolomonRemainder(dataBlocks[i], gen)
            }
            val out = ByteArray(spec.totalCodewords)
            var idx = 0
            for (i in 0 until blockDataSize) {
                for (b in 0 until spec.numBlocks) {
                    out[idx++] = dataBlocks[b][i]
                }
            }
            for (i in 0 until spec.eccPerBlock) {
                for (b in 0 until spec.numBlocks) {
                    out[idx++] = eccBlocks[b][i]
                }
            }
            return out
        }

        private fun gfMultiply(x: Int, y: Int): Int {
            var z = 0
            var a = x
            var b = y
            repeat(8) {
                if ((b and 1) != 0) z = z xor a
                val hi = (a and 0x80) != 0
                a = (a shl 1) and 0xFF
                if (hi) a = a xor 0x1D
                b = b ushr 1
            }
            return z
        }

        private fun reedSolomonGenerator(degree: Int): ByteArray {
            val result = ByteArray(degree)
            result[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (j in 0 until degree) {
                    result[j] = gfMultiply(result[j].toInt() and 0xFF, root).toByte()
                    if (j + 1 < degree) {
                        result[j] = ((result[j].toInt() and 0xFF) xor (result[j + 1].toInt() and 0xFF)).toByte()
                    }
                }
                root = gfMultiply(root, 0x02)
            }
            return result
        }

        private fun reedSolomonRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
            val result = ByteArray(divisor.size)
            for (b in data) {
                val factor = (b.toInt() and 0xFF) xor (result[0].toInt() and 0xFF)
                for (i in 0 until result.size - 1) {
                    result[i] = result[i + 1]
                }
                result[result.size - 1] = 0
                for (i in result.indices) {
                    val prod = gfMultiply(divisor[i].toInt() and 0xFF, factor)
                    result[i] = ((result[i].toInt() and 0xFF) xor prod).toByte()
                }
            }
            return result
        }
    }

    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val eccPerBlock: Int,
        val numBlocks: Int,
        val dataCapacity: Int,
        val alignmentCenters: List<Int>,
    )

    private class BitBuffer {
        private val bytes = mutableListOf<Int>()
        var length: Int = 0
            private set

        fun append(value: Int, bitCount: Int) {
            for (i in bitCount - 1 downTo 0) {
                val bit = (value ushr i) and 1
                val byteIdx = length ushr 3
                if (byteIdx >= bytes.size) bytes.add(0)
                bytes[byteIdx] = bytes[byteIdx] or (bit shl (7 - (length and 7)))
                length += 1
            }
        }

        fun toByteArray(): ByteArray = ByteArray(bytes.size) { bytes[it].toByte() }
    }
}
