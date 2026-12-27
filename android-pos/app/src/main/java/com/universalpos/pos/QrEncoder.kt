package com.universalpos.pos

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max

/**
 * Zero-dependency ISO/IEC 18004 QR Code encoder (Byte Mode, Versions 1-8, ECC Level L)
 * with 4-rule mask penalty scoring, banded ESC/POS raster bitmap output (GS v 0)
 * tuned for 58mm thermal printers (384 dots), and Android Bitmap preview.
 */
object QrEncoder {
    private val exp = IntArray(512)
    private val log = IntArray(256)

    private data class VersionSpec(
        val version: Int, val size: Int, val totalCodewords: Int, val ecPerBlock: Int,
        val g1Blocks: Int, val g1Data: Int, val g2Blocks: Int, val g2Data: Int, val align: IntArray
    )

    private val versions = arrayOf(
        VersionSpec(1, 21, 26, 7, 1, 19, 0, 0, intArrayOf()),
        VersionSpec(2, 25, 44, 10, 1, 34, 0, 0, intArrayOf(6, 18)),
        VersionSpec(3, 29, 70, 15, 1, 55, 0, 0, intArrayOf(6, 22)),
        VersionSpec(4, 33, 100, 20, 1, 80, 0, 0, intArrayOf(6, 26)),
        VersionSpec(5, 37, 134, 26, 1, 108, 0, 0, intArrayOf(6, 30)),
        VersionSpec(6, 41, 172, 18, 2, 68, 0, 0, intArrayOf(6, 34)),
        VersionSpec(7, 45, 196, 20, 2, 78, 0, 0, intArrayOf(6, 22, 38)),
        VersionSpec(8, 49, 242, 24, 2, 97, 0, 0, intArrayOf(6, 24, 42)),
    )

    private val formatInfoL = intArrayOf(0x77C4, 0x72F3, 0x7DAA, 0x789D, 0x662F, 0x6318, 0x6C41, 0x6976)
    private val versionInfo = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0x07C94, 0x085BC)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            log[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) exp[i] = exp[i - 255]
    }

    fun encode(text: String): Array<BooleanArray> {
        val payload = text.toByteArray(Charsets.UTF_8)
        val spec = versions.firstOrNull { payload.size + 2 <= it.g1Blocks * it.g1Data + it.g2Blocks * it.g2Data }
            ?: throw IllegalArgumentException("QR payload too long (${payload.size} bytes; max 192).")

        val totalData = spec.g1Blocks * spec.g1Data + spec.g2Blocks * spec.g2Data
        val bits = ArrayList<Int>(totalData * 8)
        fun pushBits(value: Int, len: Int) {
            for (i in len - 1 downTo 0) bits.add((value shr i) and 1)
        }
        pushBits(0b0100, 4)
        pushBits(payload.size, 8)
        for (b in payload) pushBits(b.toInt() and 0xFF, 8)
        pushBits(0, minOf(4, totalData * 8 - bits.size))
        while (bits.size % 8 != 0) bits.add(0)

        val codewords = ByteArray(totalData)
        var cwIdx = 0
        var i = 0
        while (i < bits.size && cwIdx < totalData) {
            var b = 0
            for (j in 0 until 8) b = (b shl 1) or bits[i + j]
            codewords[cwIdx++] = b.toByte()
            i += 8
        }
        val pads = byteArrayOf(0xEC.toByte(), 0x11)
        var pIdx = 0
        while (cwIdx < totalData) {
            codewords[cwIdx++] = pads[pIdx % 2]
            pIdx++
        }

        val dataBlocks = mutableListOf<ByteArray>()
        val ecBlocks = mutableListOf<ByteArray>()
        var offset = 0
        repeat(spec.g1Blocks) {
            val blk = codewords.copyOfRange(offset, offset + spec.g1Data)
            offset += spec.g1Data
            dataBlocks.add(blk)
            ecBlocks.add(rsEncode(blk, spec.ecPerBlock))
        }
        repeat(spec.g2Blocks) {
            val blk = codewords.copyOfRange(offset, offset + spec.g2Data)
            offset += spec.g2Data
            dataBlocks.add(blk)
            ecBlocks.add(rsEncode(blk, spec.ecPerBlock))
        }

        val stream = ByteArray(spec.totalCodewords)
        var sIdx = 0
        val maxLen = dataBlocks.maxOf { it.size }
        for (col in 0 until maxLen) {
            for (blk in dataBlocks) if (col < blk.size) stream[sIdx++] = blk[col]
        }
        for (col in 0 until spec.ecPerBlock) {
            for (blk in ecBlocks) if (col < blk.size) stream[sIdx++] = blk[col]
        }

        val n = spec.size
        val baseMat = Array(n) { BooleanArray(n) }
        val isFunc = Array(n) { BooleanArray(n) }

        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until n && c in 0 until n) {
                baseMat[r][c] = dark
                isFunc[r][c] = true
            }
        }

        fun drawFinder(r: Int, c: Int) {
            for (dr in -1..7) for (dc in -1..7) {
                val dark = (dr in 0..6 && (dc == 0 || dc == 6)) ||
                    (dc in 0..6 && (dr == 0 || dr == 6)) ||
                    (dr in 2..4 && dc in 2..4)
                setFunc(r + dr, c + dc, dark)
            }
        }

        drawFinder(0, 0)
        drawFinder(0, n - 7)
        drawFinder(n - 7, 0)
        for (k in 8 until n - 8) {
            setFunc(6, k, k % 2 == 0)
            setFunc(k, 6, k % 2 == 0)
        }
        if (spec.align.size >= 2) {
            for (ar in spec.align) for (ac in spec.align) {
                if ((ar == 6 && ac == 6) || (ar == 6 && ac == n - 7) || (ar == n - 7 && ac == 6)) continue
                for (dr in -2..2) for (dc in -2..2) {
                    setFunc(ar + dr, ac + dc, max(abs(dr), abs(dc)) != 1)
                }
            }
        }
        setFunc(n - 8, 8, true)
        for (k in 0..8) {
            if (!isFunc[8][k]) setFunc(8, k, false)
            if (!isFunc[k][8]) setFunc(k, 8, false)
        }
        for (k in 0..7) {
            setFunc(8, n - 1 - k, false)
            setFunc(n - 1 - k, 8, false)
        }
        if (spec.version >= 7) {
            val vi = versionInfo[spec.version]
            for (k in 0 until 18) {
                val bit = ((vi shr k) and 1) == 1
                val a = n - 11 + (k % 3)
                val b = k / 3
                setFunc(b, a, bit)
                setFunc(a, b, bit)
            }
        }

        var bitIdx = 0
        val totalBits = stream.size * 8
        var up = true
        var right = n - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (step in 0 until n) {
                val r = if (up) n - 1 - step else step
                for (j in 0..1) {
                    val c = right - j
                    if (isFunc[r][c]) continue
                    val dark = bitIdx < totalBits && (((stream[bitIdx shr 3].toInt() and 0xFF) shr (7 - (bitIdx and 7))) and 1) == 1
                    bitIdx++
                    baseMat[r][c] = dark
                }
            }
            up = !up
            right -= 2
        }

        var bestMat = baseMat
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val cand = Array(n) { r -> baseMat[r].copyOf() }
            for (r in 0 until n) for (c in 0 until n) {
                if (!isFunc[r][c] && shouldInvert(mask, r, c)) cand[r][c] = !cand[r][c]
            }
            writeFormatInfo(cand, n, mask)
            val p = penaltyScore(cand, n)
            if (p < bestPenalty) {
                bestPenalty = p
                bestMat = cand
            }
        }
        return bestMat
    }

    /**
     * Emits banded ESC/POS GS v 0 raster bitmap bytes centered for 58mm (384 dots) or 80mm (576 dots).
     */
    fun toEscPosRaster(text: String, lineWidthChars: Int, requestedModuleDots: Int = 6): ByteArray {
        val mat = encode(text)
        val modules = mat.size
        val quiet = 4
        val totalMods = modules + quiet * 2
        val headDots = if (lineWidthChars >= 42) 576 else 384
        val safeWidth = headDots - 16
        val maxScale = max(3, safeWidth / totalMods)
        val scale = requestedModuleDots.coerceIn(3, maxScale)
        val qrDots = totalMods * scale
        val leftPad = max(0, (headDots - qrDots) / 2)
        val widthBytes = headDots / 8
        val bandHeight = 24

        val out = ArrayList<Byte>(widthBytes * qrDots + 512)
        var bandStart = 0
        while (bandStart < qrDots) {
            val rows = minOf(bandHeight, qrDots - bandStart)
            out.add(0x1D); out.add(0x76); out.add(0x30); out.add(0x00)
            out.add((widthBytes and 0xFF).toByte()); out.add(((widthBytes shr 8) and 0xFF).toByte())
            out.add((rows and 0xFF).toByte()); out.add(((rows shr 8) and 0xFF).toByte())

            for (dy in 0 until rows) {
                val y = bandStart + dy
                val modRow = (y / scale) - quiet
                val rowBuf = ByteArray(widthBytes)
                if (modRow in 0 until modules) {
                    for (mc in 0 until modules) {
                        if (!mat[modRow][mc]) continue
                        val startX = leftPad + (mc + quiet) * scale
                        for (sx in 0 until scale) {
                            val px = startX + sx
                            if (px in 0 until headDots) {
                                rowBuf[px shr 3] = (rowBuf[px shr 3].toInt() or (0x80 shr (px and 7))).toByte()
                            }
                        }
                    }
                }
                for (b in rowBuf) out.add(b)
            }
            bandStart += bandHeight
        }
        return out.toByteArray()
    }

    /**
     * Renders an Android Bitmap for on-screen UPI QR previews (Compose Image).
     */
    fun toBitmap(text: String, scale: Int = 8): Bitmap {
        val mat = encode(text)
        val n = mat.size
        val quiet = 4
        val total = (n + quiet * 2) * scale
        val pixels = IntArray(total * total) { Color.WHITE }
        for (r in 0 until n) {
            for (c in 0 until n) {
                if (!mat[r][c]) continue
                val y0 = (r + quiet) * scale
                val x0 = (c + quiet) * scale
                for (dy in 0 until scale) {
                    val rowOff = (y0 + dy) * total
                    for (dx in 0 until scale) {
                        pixels[rowOff + x0 + dx] = Color.BLACK
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, total, total, Bitmap.Config.ARGB_8888)
    }

    private fun shouldInvert(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> ((r / 2) + (c / 3)) % 2 == 0
        5 -> ((r * c) % 2 + (r * c) % 3) == 0
        6 -> (((r * c) % 2 + (r * c) % 3) % 2) == 0
        7 -> (((r + c) % 2 + (r * c) % 3) % 2) == 0
        else -> false
    }

    private fun writeFormatInfo(mat: Array<BooleanArray>, n: Int, mask: Int) {
        val fmt = formatInfoL[mask]
        fun bit(i: Int) = ((fmt shr i) and 1) == 1
        for (k in 0..5) mat[8][k] = bit(14 - k)
        mat[8][7] = bit(8)
        mat[8][8] = bit(7)
        mat[7][8] = bit(6)
        for (k in 0..5) mat[5 - k][8] = bit(k)
        for (k in 0..7) mat[8][n - 1 - k] = bit(k)
        for (k in 0..6) mat[n - 1 - k][8] = bit(14 - k)
    }

    private fun penaltyScore(mat: Array<BooleanArray>, n: Int): Int {
        var p = 0
        for (r in 0 until n) {
            var run = 1
            for (c in 1 until n) {
                if (mat[r][c] == mat[r][c - 1]) run++ else { if (run >= 5) p += 3 + (run - 5); run = 1 }
            }
            if (run >= 5) p += 3 + (run - 5)
        }
        for (c in 0 until n) {
            var run = 1
            for (r in 1 until n) {
                if (mat[r][c] == mat[r - 1][c]) run++ else { if (run >= 5) p += 3 + (run - 5); run = 1 }
            }
            if (run >= 5) p += 3 + (run - 5)
        }
        for (r in 0 until n - 1) for (c in 0 until n - 1) {
            if (mat[r][c] == mat[r][c + 1] && mat[r][c] == mat[r + 1][c] && mat[r][c] == mat[r + 1][c + 1]) p += 3
        }
        var dark = 0
        for (r in 0 until n) for (c in 0 until n) if (mat[r][c]) dark++
        val pct = dark * 100 / (n * n)
        p += abs(pct - 50) / 5 * 10
        return p
    }

    private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    private fun polyMul(p: IntArray, q: IntArray): IntArray {
        val r = IntArray(p.size + q.size - 1)
        for (i in p.indices) for (j in q.indices) r[i + j] = r[i + j] xor gfMul(p[i], q[j])
        return r
    }

    private fun rsEncode(data: ByteArray, ecCount: Int): ByteArray {
        var gen = intArrayOf(1)
        for (i in 0 until ecCount) gen = polyMul(gen, intArrayOf(1, exp[i]))
        val res = IntArray(data.size + ecCount)
        for (i in data.indices) res[i] = data[i].toInt() and 0xFF
        for (i in data.indices) {
            val f = res[i]
            if (f != 0) for (j in gen.indices) res[i + j] = res[i + j] xor gfMul(gen[j], f)
        }
        return ByteArray(ecCount) { res[data.size + it].toByte() }
    }
}
