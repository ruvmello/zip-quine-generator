package zip

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale
import java.util.zip.Deflater
import utils.getByteArrayOf2Bytes
import utils.getByteArrayOf4Bytes
import utils.reverseBitsInt

/**
 * Generates a compressed ZIP quine with overlapping members.
 *
 * Unlike [ZIPArchiver] (which is limited to roughly 32 KiB of compressed input because the self
 * member has to fit into the bootstrap window), this generator packs the archive into a chain of
 * payload "cells". Every cell is a DEFLATE stored block whose header sits in the uncompressed
 * stream of the next cell, so members may overlap physically and may be arbitrarily large
 * (up to the ZIP32 limits). Extra files are compressed with real DEFLATE streams as well.
 *
 * The archive contains the input files plus a byte-identical copy of the archive itself under
 * [zipName]'s basename. It is intentionally non-standard in the sense that member records share
 * physical bytes; 7-Zip extracts it correctly, while strict readers such as Python's zipfile
 * module reject the overlap.
 *
 * The algorithm is a Kotlin port of the generator from the article
 * "关于压缩的各种探索" by Mabbs (https://github.com/Mabbs/mabbs.github.io).
 */
class OverlapZIPArchiver(private val zipName: String, private val debug: Boolean = false) {

    private data class RawEntry(
        val name: String,
        val data: ByteArray,
        val isDir: Boolean,
        var mode: Int,
    )

    private class Entry(
        val name: String,
        val encoded: ByteArray,
        val data: ByteArray,
        val isDir: Boolean,
        val mode: Int,
    ) {
        var crc: Int = 0
        var method: Int = 0
        var size: Int = 0
        var csize: Int = 0
        var localOffset: Int = 0
        var cellIndex: Int = 0
        var cellRelative: Int = 0
    }

    private data class Connector(val lc: Int, val m: Int, val c1: Int)

    private class Geometry(
        val lc: Int,
        val m: Int,
        val unit: ByteArray,
        val pHead: Int,
        val k: Int,
        val head: ByteArray,
        val headFinal: ByteArray,
    )

    private class LargePlan(
        val g: Geometry,
        val count: Int,
        val first: Int,
        val middle: Int,
        val last: Int,
        val extra: Int,
        val physical: Int,
        val csize: Int,
    )

    private class Fit(val start: Int, val a2: Int, val z: ByteArray)

    private class CellSol(val start: Int, val a2: Int, val z: ByteArray, val final: Boolean)

    private class IncompressibleException(message: String) : RuntimeException(message)

    // ------------------------------------------------------------------ bit writer

    private class Bits {
        private val out = ByteArrayOutputStream()
        private var acc = 0L
        private var count = 0

        var totalBits = 0
            private set

        fun put(value: Int, width: Int) = put(value.toLong() and 0xffffffffL, width)

        fun put(value: Long, width: Int) {
            if (width == 0) return
            require(width in 1..57) { "invalid bit width $width" }
            require(value >= 0 && value < (1L shl width)) { "value=$value width=$width" }
            acc = acc or (value shl count)
            count += width
            totalBits += width
            while (count >= 8) {
                out.write((acc and 0xffL).toInt())
                acc = acc ushr 8
                count -= 8
            }
        }

        fun align() {
            if (count > 0) {
                out.write((acc and 0xffL).toInt())
                acc = 0
                count = 0
            }
        }

        fun bytes(): ByteArray {
            align()
            return out.toByteArray()
        }
    }

    companion object {
        private val EMPTY = ByteArray(0)

        private val LBASE = intArrayOf(
            3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59,
            67, 83, 99, 115, 131, 163, 195, 227, 258,
        )
        private val LBITS = intArrayOf(
            0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3,
            4, 4, 4, 4, 5, 5, 5, 5, 0,
        )
        private val DBASE = intArrayOf(
            1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769,
            1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
        )
        private val DBITS = intArrayOf(
            0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8,
            9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
        )
        private val CL_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1)
        private val CL_LEN = mapOf(0 to 1, 1 to 3, 17 to 3, 18 to 2)
        // CL codes in stream order (MSB of the Huffman code first):
        //   0 -> "0", 18 -> "10", 1 -> "110", 17 -> "111"
        private val CL_CODE = mapOf(0 to Pair(0b0, 1), 18 to Pair(0b1, 2), 1 to Pair(0b011, 3), 17 to Pair(0b111, 3))

        // (cell length, zero-length prefix, code lengths per unit copy).
        // Exhaustively found for the fixed distance-8 match used by unitBytes().
        private val CONNECTORS = listOf(
            Connector(576, 9, 129), Connector(639, 9, 129), Connector(927, 33, 118), Connector(32872, 1, 128),
            Connector(33772, 49, 118), Connector(39936, 17, 120), Connector(39951, 17, 120), Connector(39953, 9, 124),
            Connector(39999, 17, 120), Connector(40732, 41, 108), Connector(40944, 17, 120), Connector(45559, 33, 124),
            Connector(45560, 33, 120), Connector(49300, 1, 134), Connector(49934, 57, 107), Connector(50078, 49, 107),
            Connector(57356, 49, 118), Connector(57373, 1, 129), Connector(57374, 25, 117), Connector(57572, 1, 133),
            Connector(57599, 41, 118), Connector(57854, 41, 117), Connector(58126, 57, 107), Connector(58319, 49, 107),
            Connector(59264, 25, 117), Connector(59390, 25, 117), Connector(60536, 41, 120), Connector(60540, 41, 118),
            Connector(61540, 9, 129), Connector(61903, 49, 107), Connector(63495, 25, 118), Connector(63544, 33, 118),
            Connector(63608, 33, 117), Connector(63743, 41, 118), Connector(63943, 41, 110), Connector(63984, 25, 118),
            Connector(64423, 25, 124), Connector(64551, 25, 120), Connector(65048, 49, 117), Connector(65311, 33, 118),
            Connector(65420, 49, 118), Connector(65436, 25, 120),
        )

        private const val LEVEL = 9
        private const val WINDOW = 32768
        private val BIG = CONNECTORS.maxByOrNull { it.lc }!!

        private const val UTF8_FLAG = 0x800
        private const val UINT32 = 0xffffffffL

        private fun crc32(data: ByteArray): Int {
            val bytes = CRC32Engine.calculateCRC(data)
            return (bytes[0].toInt() and 0xff) or
                ((bytes[1].toInt() and 0xff) shl 8) or
                ((bytes[2].toInt() and 0xff) shl 16) or
                ((bytes[3].toInt() and 0xff) shl 24)
        }

        private fun symbol(bits: Bits, s: Int) {
            val code: Int
            val width: Int
            when {
                s <= 143 -> { code = 0x30 + s; width = 8 }
                s <= 255 -> { code = 0x190 + s - 144; width = 9 }
                s <= 279 -> { code = s - 256; width = 7 }
                else -> { code = 0xc0 + s - 280; width = 8 }
            }
            bits.put(reverseBitsInt(code) ushr (32 - width), width)
        }

        private fun number(value: Int, bases: IntArray, widths: IntArray): Triple<Int, Int, Int> {
            for (i in bases.indices) {
                if (bases[i] <= value && value < bases[i] + (1 shl widths[i])) {
                    return Triple(i, value - bases[i], widths[i])
                }
            }
            throw IllegalArgumentException("value $value is not representable")
        }

        /** Fixed-Huffman DEFLATE block that copies [length] bytes from [distance], then closes the stream. */
        private fun copyCode(length: Int, distance: Int): ByteArray {
            require(length >= 3 && distance in 1..32768) { "invalid copy code length=$length distance=$distance" }
            val bits = Bits()
            bits.put(2, 3)
            var remaining = length
            while (remaining > 0) {
                var size = minOf(258, remaining)
                if (remaining - size in 1..2) size -= 3 - (remaining - size)
                val (slot, extra, width) = number(size, LBASE, LBITS)
                symbol(bits, 257 + slot)
                bits.put(extra, width)
                val (distanceSlot, distanceExtra, distanceWidth) = number(distance, DBASE, DBITS)
                bits.put(reverseBitsInt(distanceSlot) ushr 27, 5)
                bits.put(distanceExtra, distanceWidth)
                remaining -= size
            }
            symbol(bits, 256)
            bits.put(0, 3)
            bits.align()
            bits.put(0, 16)
            bits.put(0xffff, 16)
            return bits.bytes()
        }

        private fun rawHeader(size: Int): ByteArray {
            require(size in 0..65535)
            return byteArrayOf(0) + getByteArrayOf2Bytes(size) + getByteArrayOf2Bytes(size xor 0xffff)
        }

        private fun unitBytes(lc: Int, final: Boolean): ByteArray =
            byteArrayOf(0x82.toByte(), 0xd1.toByte(), (if (final) 0x80 else 0x00).toByte(), 0) +
                getByteArrayOf2Bytes(lc) + getByteArrayOf2Bytes(lc xor 0xffff)

        private fun connectorTail(unit: ByteArray, m: Int): ByteArray {
            val w = Bits()
            w.put(4, 3)          // BFINAL=0, BTYPE=10
            w.put(0, 5)          // HLIT=0 -> 257 literal lengths
            w.put(29, 5)         // HDIST=29 -> 30 distance codes
            w.put(14, 4)         // HCLEN=14 -> 18 CL lengths
            for (s in CL_ORDER) w.put(CL_LEN[s] ?: 0, 3)
            check(w.totalBits == 71)
            w.put(0L, m)         // m zero lengths (m == 1 mod 8)
            check(w.totalBits % 8 == 0)
            for (b in unit) w.put(b.toInt() and 0xff, 8)
            return w.bytes()
        }

        private fun payloadHead(m: Int, c1: Int, final: Boolean): ByteArray {
            val windowEnd = m + 2 * c1
            val firstFree = maxOf(257, windowEnd)
            val count = 287 - firstFree
            if (count < 2) throw IllegalArgumentException("no free distance codes")
            val w = Bits()
            for (i in 0 until count) {
                val (code, width) = if (i < 2) CL_CODE[1]!! else CL_CODE[0]!!
                w.put(code, width)
            }
            w.put(1, 1)                            // EOB (literal code 1)
            w.put(if (final) 1 else 0, 3)          // stored block header
            w.align()
            return w.bytes()
        }

        private fun geometry(connector: Connector): Geometry {
            val head = payloadHead(connector.m, connector.c1, false)
            return Geometry(
                lc = connector.lc,
                m = connector.m,
                unit = unitBytes(connector.lc, final = false),
                pHead = head.size + 4,
                k = 8 + (71 + connector.m) / 8,
                head = head,
                headFinal = payloadHead(connector.m, connector.c1, true),
            )
        }

        private fun stamp(epoch: Long): Pair<Int, Int> {
            if (epoch <= 315532800L) return Pair(0, 33)
            val t = Instant.ofEpochSecond(minOf(epoch, 4354819198L)).atOffset(ZoneOffset.UTC)
            val time = (t.hour shl 11) or (t.minute shl 5) or (t.second / 2)
            val date = ((t.year - 1980) shl 9) or (t.monthValue shl 5) or t.dayOfMonth
            return Pair(time, date)
        }

        private fun extraPadding(size: Int): ByteArray {
            if (size == 0) return EMPTY
            if (size < 4) throw IllegalArgumentException("extra padding needs at least four bytes")
            return getByteArrayOf2Bytes(0xca05) + getByteArrayOf2Bytes(size - 4) + ByteArray(size - 4)
        }

        private fun localHeader(e: Entry, extra: ByteArray = EMPTY): ByteArray {
            val (tm, dt) = stamp(0)
            val out = ByteArrayOutputStream(30 + e.encoded.size + extra.size)
            out.write(getByteArrayOf4Bytes(0x04034b50))
            out.write(getByteArrayOf2Bytes(20))
            out.write(getByteArrayOf2Bytes(UTF8_FLAG))
            out.write(getByteArrayOf2Bytes(e.method))
            out.write(getByteArrayOf2Bytes(tm))
            out.write(getByteArrayOf2Bytes(dt))
            out.write(getByteArrayOf4Bytes(e.crc))
            out.write(getByteArrayOf4Bytes(e.csize))
            out.write(getByteArrayOf4Bytes(e.size))
            out.write(getByteArrayOf2Bytes(e.encoded.size))
            out.write(getByteArrayOf2Bytes(extra.size))
            out.write(e.encoded)
            out.write(extra)
            return out.toByteArray()
        }

        private fun centralHeader(e: Entry, extra: ByteArray = EMPTY, extraSize: Int = extra.size): ByteArray {
            val (tm, dt) = stamp(0)
            val attrs = ((e.mode and 0xffff) shl 16) or (if (e.isDir) 0x10 else 0)
            val out = ByteArrayOutputStream(46 + e.encoded.size + extra.size)
            out.write(getByteArrayOf4Bytes(0x02014b50))
            out.write(getByteArrayOf2Bytes((3 shl 8) or 20))
            out.write(getByteArrayOf2Bytes(20))
            out.write(getByteArrayOf2Bytes(UTF8_FLAG))
            out.write(getByteArrayOf2Bytes(e.method))
            out.write(getByteArrayOf2Bytes(tm))
            out.write(getByteArrayOf2Bytes(dt))
            out.write(getByteArrayOf4Bytes(e.crc))
            out.write(getByteArrayOf4Bytes(e.csize))
            out.write(getByteArrayOf4Bytes(e.size))
            out.write(getByteArrayOf2Bytes(e.encoded.size))
            out.write(getByteArrayOf2Bytes(extraSize))
            out.write(getByteArrayOf2Bytes(0)) // comment length
            out.write(getByteArrayOf2Bytes(0)) // disk number start
            out.write(getByteArrayOf2Bytes(0)) // internal attributes
            out.write(getByteArrayOf4Bytes(attrs))
            out.write(getByteArrayOf4Bytes(e.localOffset))
            out.write(e.encoded)
            out.write(extra)
            return out.toByteArray()
        }

        private fun eocd(numberOfFiles: Int, cdSize: Int, cdOffset: Int): ByteArray {
            val out = ByteArrayOutputStream(22)
            out.write(getByteArrayOf4Bytes(0x06054b50))
            out.write(getByteArrayOf2Bytes(0)) // disk number
            out.write(getByteArrayOf2Bytes(0)) // disk with central directory
            out.write(getByteArrayOf2Bytes(numberOfFiles))
            out.write(getByteArrayOf2Bytes(numberOfFiles))
            out.write(getByteArrayOf4Bytes(cdSize))
            out.write(getByteArrayOf4Bytes(cdOffset))
            out.write(getByteArrayOf2Bytes(4)) // comment length (four zero bytes reserved by the layout)
            return out.toByteArray()
        }

        // ------------------------------------------------------------------ compression layer

        /**
         * Raw DEFLATE of data[a:b], primed with the 32 KiB that precede a.
         *
         * Non-final output ends on a byte boundary (sync flush), so a connector can follow it. The
         * decoder window is the real output, so the dictionary is simply the raw bytes before a,
         * regardless of how they were encoded.
         */
        private fun dz(data: ByteArray, a: Int, b: Int, final: Boolean): ByteArray {
            val deflater = Deflater(LEVEL, true)
            try {
                deflater.setStrategy(Deflater.DEFAULT_STRATEGY)
                if (a > 0) {
                    val from = maxOf(0, a - WINDOW)
                    deflater.setDictionary(data, from, a - from)
                }
                deflater.setInput(data, a, b - a)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                if (final) {
                    deflater.finish()
                    while (!deflater.finished()) {
                        val n = deflater.deflate(buf)
                        if (n > 0) out.write(buf, 0, n)
                    }
                } else {
                    while (true) {
                        val n = deflater.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH)
                        if (n > 0) out.write(buf, 0, n)
                        if (n == 0) break
                    }
                }
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        /**
         * Pick (start, a2, z): data[start:a2] stored raw plus z = DEFLATE of data[a2:end] fill
         * exactly cap bytes, covering data[start:end]. Coverage is maximal when a2 is the smallest
         * start whose compressed size still fits.
         */
        private fun fitCell(data: ByteArray, end: Int, cap: Int, final: Boolean, rho: Double): Fit? {
            val cache = HashMap<Int, ByteArray>()
            fun z(a: Int): ByteArray = cache.getOrPut(a) { dz(data, a, end, final) }
            fun ok(a: Int): Boolean = z(a).size <= cap

            if (end <= 0 || !ok(end)) return null
            val a2: Int
            if (ok(0)) {
                a2 = 0
            } else {
                var a = maxOf(0, end - (cap / maxOf(rho, 1e-3)).toInt())
                for (iteration in 0 until 6) {
                    val zs = z(a).size
                    if (zs == cap) break
                    val new = minOf(maxOf(end - ((end - a).toDouble() * cap / zs).toInt(), 0), end)
                    if (new == a) break
                    a = new
                }
                var step = 256
                var good: Int
                var bad: Int
                if (ok(a)) {
                    good = a
                    bad = maxOf(0, a - step)
                    while (ok(bad)) {
                        good = bad
                        step *= 4
                        bad = maxOf(0, bad - step)
                    }
                } else {
                    bad = a
                    good = minOf(end, a + step)
                    while (!ok(good)) {
                        bad = good
                        step *= 4
                        good = minOf(end, good + step)
                    }
                }
                while (good - bad > 1) {
                    val mid = (good + bad) / 2
                    if (ok(mid)) good = mid else bad = mid
                }
                a2 = good
            }
            for (a2c in a2..minOf(end, a2 + 1024)) {
                val zs = z(a2c)
                val r = cap - zs.size
                if (r >= 0 && a2c - r >= 0) return Fit(a2c - r, a2c, zs)
            }
            return null
        }

        private fun bigCellsCompressed(e: Entry): List<ByteArray> {
            val data = e.data
            val n = e.encoded.size
            val bigN = data.size
            val connector = BIG
            val g = geometry(connector)
            val ph = g.pHead
            val k = g.k
            val rho = dz(data, 0, bigN, true).size.toDouble() / maxOf(bigN, 1)
            val rev = ArrayList<CellSol>()
            var end = bigN
            var z0: ByteArray
            var final: Boolean
            while (true) {
                final = rev.isEmpty()
                val worthTrying = end * rho <= 2 * 65535
                z0 = if (end > 0 && worthTrying) dz(data, 0, end, final) else EMPTY
                if (worthTrying && 30 + n + z0.size + (if (final) 8 else k) <= 65535) break
                val cap = g.lc - ph - (if (final) 8 else k)
                val sol = fitCell(data, end, cap, final, rho)
                    ?: throw IncompressibleException("no exact fit for ${e.name}")
                if (sol.start < 0 || sol.start >= end) throw IncompressibleException("cell made no progress for ${e.name}")
                rev.add(CellSol(sol.start, sol.a2, sol.z, final))
                end = sol.start
                if (rev.size > 4096) throw IncompressibleException("too many cells for ${e.name}")
            }
            rev.reverse()
            val tail = connectorTail(g.unit, connector.m)
            var csize = z0.size + (if (rev.isNotEmpty()) k + 8 else 0)
            for (sol in rev) {
                csize += ph + (sol.a2 - sol.start) + sol.z.size + (if (sol.final) 0 else k + 8)
            }
            e.method = 8
            e.csize = csize
            val cells = ArrayList<ByteArray>()
            val firstCell = ByteArrayOutputStream()
            firstCell.write(localHeader(e))
            firstCell.write(z0)
            firstCell.write(if (rev.isNotEmpty()) tail else ByteArray(8))
            cells.add(firstCell.toByteArray())
            for (sol in rev) {
                val r = sol.a2 - sol.start
                val cell = ByteArrayOutputStream(g.lc)
                cell.write(g.head)
                cell.write(getByteArrayOf2Bytes(r))
                cell.write(getByteArrayOf2Bytes(r xor 0xffff))
                cell.write(data, sol.start, r)
                cell.write(sol.z)
                cell.write(if (sol.final) ByteArray(8) else tail)
                val bytes = cell.toByteArray()
                if (bytes.size != g.lc) throw IllegalStateException("compressed cell length mismatch")
                cells.add(bytes)
            }
            return cells
        }

        private fun largePlan(e: Entry): LargePlan {
            var best: LargePlan? = null
            val base = 30 + e.encoded.size
            for (connector in CONNECTORS) {
                val g = geometry(connector)
                val firstCap = g.lc - base - 5 - g.k
                val middleCap = g.lc - g.pHead - g.k
                val lastCap = g.lc - g.pHead - 8
                if (minOf(firstCap, middleCap, lastCap) < 4) continue
                val count = 2 + maxOf(0, (e.size - firstCap - lastCap + middleCap - 1) / middleCap)
                val left = e.size - (count - 2) * middleCap
                var first = minOf(firstCap, left - 4)
                if (first < 1) continue
                var extra = firstCap - first
                if (extra in 1..3) {
                    first -= 4 - extra
                    extra = 4
                }
                val last = left - first
                if (last !in 1..lastCap) continue
                val physical = count * g.lc + (count - 1) * 8
                val candidate = LargePlan(
                    g = g,
                    count = count,
                    first = first,
                    middle = middleCap,
                    last = last,
                    extra = extra,
                    physical = physical,
                    csize = e.size + 5 + (count - 1) * (g.k + 8 + g.pHead),
                )
                if (best == null || physical < best.physical) best = candidate
            }
            return best ?: throw IncompressibleException("cannot fit payload layout for ${e.name}")
        }

        /** Original layout for incompressible payloads: DEFLATE stored blocks only. */
        private fun bigCellsStored(e: Entry, baseIndex: Int): List<ByteArray> {
            val g = largePlan(e)
            e.method = 8
            e.csize = g.csize
            e.cellIndex = baseIndex
            e.cellRelative = 0
            val cells = ArrayList<ByteArray>()
            val tail = connectorTail(g.g.unit, g.g.m)
            var at = g.first
            val firstCell = ByteArrayOutputStream()
            firstCell.write(localHeader(e, extraPadding(g.extra)))
            firstCell.write(byteArrayOf(0))
            firstCell.write(getByteArrayOf2Bytes(at))
            firstCell.write(getByteArrayOf2Bytes(at xor 0xffff))
            firstCell.write(e.data, 0, at)
            firstCell.write(tail)
            val firstBytes = firstCell.toByteArray()
            if (firstBytes.size != g.g.lc) throw IllegalStateException("first payload cell length mismatch")
            cells.add(firstBytes)
            for (index in 1 until g.count) {
                val last = index == g.count - 1
                val size = if (last) g.last else g.middle
                val cell = ByteArrayOutputStream(g.g.lc)
                cell.write(if (last) g.g.headFinal else g.g.head)
                cell.write(getByteArrayOf2Bytes(size))
                cell.write(getByteArrayOf2Bytes(size xor 0xffff))
                cell.write(e.data, at, size)
                at += size
                if (last) {
                    val remaining = g.g.lc - cell.size()
                    cell.write(ByteArray(remaining))
                } else {
                    cell.write(tail)
                }
                val bytes = cell.toByteArray()
                if (bytes.size != g.g.lc) throw IllegalStateException("payload cell length mismatch")
                cells.add(bytes)
            }
            if (at != e.size) throw IllegalStateException("payload split length mismatch")
            return cells
        }

        // ------------------------------------------------------------------ archive assembly

        private fun archiveName(value: String): String {
            val normalized = value.replace('\\', '/')
            if (normalized.startsWith("/") || normalized.contains('\u0000')) {
                throw IllegalArgumentException("invalid archive path: $value")
            }
            val parts = normalized.split('/')
            for (part in parts) {
                if (part == ".." || part.contains(':')) {
                    throw IllegalArgumentException("archive paths must be relative, without .. or drive names: $value")
                }
            }
            val name = parts.filter { it.isNotEmpty() && it != "." }.joinToString("/")
            if (name.isEmpty()) throw IllegalArgumentException("archive member name must not be empty")
            if (name.toByteArray(Charsets.UTF_8).size > 65535) {
                throw IllegalArgumentException("UTF-8 archive path exceeds the ZIP filename limit")
            }
            return name
        }

        private fun joinName(prefix: String, name: String): String =
            if (prefix.isEmpty()) archiveName(name) else archiveName("$prefix/$name")

        private fun makeEntry(raw: RawEntry): Entry {
            val dir = raw.isDir
            val name = archiveName(raw.name) + if (dir) "/" else ""
            val encoded = name.toByteArray(Charsets.UTF_8)
            if (encoded.size > 60000) throw IllegalArgumentException("UTF-8 archive path exceeds 60000 bytes: $name")
            if (dir && raw.data.isNotEmpty()) throw IllegalArgumentException("directory entries cannot have data")
            return Entry(name, encoded, raw.data, dir, raw.mode).also {
                it.crc = crc32(raw.data)
                it.method = 0
                it.size = raw.data.size
                it.csize = raw.data.size
            }
        }

        private fun build(rawEntries: List<RawEntry>, selfName: String): ByteArray {
            val items = rawEntries.map { makeEntry(it) }
            val me = makeEntry(RawEntry(selfName, EMPTY, false, 0x81a4)) // S_IFREG | 0644
            if (me.encoded.size > 32000) {
                throw IllegalArgumentException("self member name is too long for the bootstrap window")
            }
            val lowerNames = ArrayList<String>(items.size + 1)
            lowerNames.add(me.name.trimEnd('/').lowercase(Locale.ROOT))
            for (e in items) lowerNames.add(e.name.trimEnd('/').lowercase(Locale.ROOT))
            if (lowerNames.toSet().size != lowerNames.size) {
                throw IllegalArgumentException("duplicate or case-colliding member names")
            }
            if (items.size + 1 >= 65535) {
                throw IllegalArgumentException("ZIP64 is not implemented: too many members")
            }
            me.method = 8
            me.crc = 0
            me.localOffset = 0

            val h = 30 + me.encoded.size + 260
            val p0 = h + 5
            val plantAt = 30 + me.encoded.size + 12
            val first = copyCode(p0, p0)
            var jump: ByteArray? = null
            for (length in 3 until 4096) {
                val code = copyCode(length, 2 * p0 - plantAt)
                if (length == first.size + code.size + 5) {
                    jump = code
                    break
                }
            }
            if (jump == null) throw IllegalStateException("no bootstrap layout for this self name")
            if (first.size + jump.size + 5 > 248) {
                throw IllegalArgumentException("self member name needs a bootstrap template larger than 248 bytes; use a shorter name")
            }
            val prefixSize = h + 5 + p0 + first.size + jump.size + 5

            val cells = ArrayList<ByteArray>()
            val pending = ByteArrayOutputStream()
            val pendingEntries = ArrayList<Pair<Entry, Int>>()

            fun flushSmall() {
                if (pendingEntries.isNotEmpty()) {
                    val bytes = pending.toByteArray() + ByteArray(8)
                    val index = cells.size
                    for ((e, rel) in pendingEntries) {
                        e.cellIndex = index
                        e.cellRelative = rel
                    }
                    cells.add(bytes)
                    pending.reset()
                    pendingEntries.clear()
                }
            }

            for (e in items) {
                var stream = e.data
                if (stream.isNotEmpty()) {
                    val z = dz(stream, 0, stream.size, true)
                    if (z.size < stream.size) {
                        e.method = 8
                        e.csize = z.size
                        stream = z
                    }
                }
                val recordSize = 30 + e.encoded.size + stream.size
                if (recordSize <= 65527) {
                    if (pending.size() + recordSize > 65527) flushSmall()
                    pendingEntries.add(Pair(e, pending.size()))
                    pending.write(localHeader(e))
                    pending.write(stream)
                    continue
                }
                flushSmall()
                e.cellIndex = cells.size
                e.cellRelative = 0
                try {
                    if (e.method != 8 || stream.size > 0.98 * e.data.size) throw IncompressibleException("incompressible")
                    cells.addAll(bigCellsCompressed(e))
                } catch (ex: IncompressibleException) {
                    e.method = 0
                    e.csize = e.size
                    cells.addAll(bigCellsStored(e, cells.size))
                }
            }
            flushSmall()

            val offsets = IntArray(cells.size)
            var position = prefixSize
            for (i in cells.indices) {
                offsets[i] = position
                position += cells[i].size + 8
            }
            for (e in items) e.localOffset = offsets[e.cellIndex] + e.cellRelative

            // Directory cell boundaries are hidden inside a valid custom extra TLV.
            // Its data is the 8-byte seed in the cell plus the next actual 8-byte unit.
            val allEntries = ArrayList<Entry>(items.size + 1)
            allEntries.addAll(items)
            allEntries.add(me)
            val batches = ArrayList<MutableList<Entry>>()
            var current = ArrayList<Entry>()
            var batchSize = 0
            for (e in allEntries) {
                val recordSize = 46 + e.encoded.size
                if (batchSize + recordSize > 65000 && current.isNotEmpty()) {
                    batches.add(current)
                    current = ArrayList()
                    batchSize = 0
                }
                current.add(e)
                batchSize += recordSize
            }
            batches.add(current)

            val cdStart = if (cells.isNotEmpty()) position else prefixSize
            val cdSize = allEntries.sumOf { 46 + it.encoded.size } + 20 * (batches.size - 1)
            val directorySizes = batches.mapIndexed { i, batch ->
                batch.sumOf { 46 + it.encoded.size } + if (i < batches.size - 1) 12 else 26
            }
            val totalLong = prefixSize.toLong() + cells.sumOf { it.size.toLong() } +
                directorySizes.sumOf { it.toLong() } + 8L * (cells.size + batches.size - 1)
            if (totalLong >= Int.MAX_VALUE) throw IllegalArgumentException("archive exceeds this generator's size limit")
            val total = totalLong.toInt()
            me.size = total
            me.csize = total - h

            val eocdBytes = eocd(allEntries.size, cdSize, cdStart)
            for ((i, batch) in batches.withIndex()) {
                val buf = ByteArrayOutputStream()
                for ((j, e) in batch.withIndex()) {
                    if (i < batches.size - 1 && j == batch.size - 1) {
                        val partial = getByteArrayOf2Bytes(0xca04) + getByteArrayOf2Bytes(16) + ByteArray(8)
                        buf.write(centralHeader(e, partial, 20))
                    } else {
                        buf.write(centralHeader(e))
                    }
                }
                if (i == batches.size - 1) {
                    buf.write(eocdBytes)
                    buf.write(ByteArray(4))
                }
                val bytes = buf.toByteArray()
                if (bytes.size != directorySizes[i]) throw IllegalStateException("directory cell length mismatch")
                cells.add(bytes)
            }
            for (cell in cells) {
                if (cell.isEmpty() || cell.size > 65535) {
                    throw IllegalArgumentException("cell exceeds Deflate stored-block bounds")
                }
            }

            val units = cells.mapIndexed { i, cell -> unitBytes(cell.size, i == cells.size - 1) }
            for (i in 0 until cells.size - 1) {
                val cell = cells[i]
                System.arraycopy(units[i + 1], 0, cell, cell.size - 8, 8)
            }

            val extra = ByteArray(256)
            "VACUUM04".toByteArray(Charsets.US_ASCII).copyInto(extra, 0)
            var firstRaw = rawHeader(cells[0].size)
            if (cells.size == 1) firstRaw = byteArrayOf(1) + firstRaw.copyOfRange(1, firstRaw.size)
            val plant = first + jump + firstRaw
            plant.copyInto(extra, 8)
            val header = localHeader(me, getByteArrayOf2Bytes(0xca03) + getByteArrayOf2Bytes(extra.size) + extra)
            if (header.size != h) throw IllegalStateException("self header length mismatch")

            val archiveOut = ByteArrayOutputStream(total)
            archiveOut.write(header)
            archiveOut.write(rawHeader(p0))
            archiveOut.write(header)
            archiveOut.write(rawHeader(p0))
            archiveOut.write(first)
            archiveOut.write(jump)
            archiveOut.write(firstRaw)
            for (i in cells.indices) {
                if (i > 0) archiveOut.write(units[i])
                archiveOut.write(cells[i])
            }
            val archive = archiveOut.toByteArray()
            if (archive.size != total) throw IllegalStateException("archive length mismatch")

            // Solve the self-referential CRC with the repository's rank-1 CRC engine: both copies
            // of the self local header and the self central-directory record share the same CRC
            // field, and the whole archive CRC must equal it.
            val firstHeaderCrc = 14
            val secondHeaderCrc = h + 5 + 14
            val centralSelfCrc = total - 26 - (46 + me.encoded.size) + 16
            val crcOffsets = setOf(firstHeaderCrc, secondHeaderCrc, centralSelfCrc)
            CRC32Engine.solveRank1CRC(archive, crcOffsets)
            val solved = (archive[firstHeaderCrc].toInt() and 0xff) or
                ((archive[firstHeaderCrc + 1].toInt() and 0xff) shl 8) or
                ((archive[firstHeaderCrc + 2].toInt() and 0xff) shl 16) or
                ((archive[firstHeaderCrc + 3].toInt() and 0xff) shl 24)
            if (crcOffsets.any { offset ->
                    !archive.copyOfRange(offset, offset + 4).contentEquals(archive.copyOfRange(firstHeaderCrc, firstHeaderCrc + 4))
                } || crc32(archive) != solved) {
                throw IllegalStateException("archive CRC solve failed")
            }
            return archive
        }
    }

    // ---------------------------------------------------------------------- public API

    /**
     * Create the overlapping ZIP quine at [zipName] containing [inputFiles] and the archive itself.
     *
     * A single directory input packs its contents; multiple inputs retain their basenames.
     */
    fun createZipFile(inputFiles: List<String>) {
        if (inputFiles.isEmpty()) {
            throw IllegalArgumentException("no input files given")
        }
        val outPath = Path.of(zipName).toAbsolutePath().normalize()
        val selfName = outPath.fileName.toString()
        val rawEntries = ArrayList<RawEntry>()
        val entryByName = HashMap<String, RawEntry>()
        val caseNames = HashMap<String, String>()
        val placeholderDirs = HashSet<String>()
        var excluded = false

        fun add(name: String, kind: String, mode: Int, data: ByteArray) {
            val clean = archiveName(name)
            val old = entryByName[clean]
            if (old != null) {
                if (kind == "directory" && old.isDir && clean in placeholderDirs) {
                    old.mode = mode
                    placeholderDirs.remove(clean)
                    return
                }
                throw IllegalArgumentException("duplicate archive path: $clean")
            }
            val folded = clean.lowercase(Locale.ROOT)
            if (caseNames.containsKey(folded)) {
                throw IllegalArgumentException("archive paths collide on case-insensitive systems: $clean")
            }
            val entry = RawEntry(clean, data, kind == "directory", mode)
            rawEntries.add(entry)
            entryByName[clean] = entry
            caseNames[folded] = clean
        }

        fun parents(name: String) {
            val parts = name.split('/')
            for (end in 1 until parts.size) {
                val parent = parts.subList(0, end).joinToString("/")
                val existing = entryByName[parent]
                if (existing != null) {
                    if (!existing.isDir) throw IllegalArgumentException("archive parent is not a directory: $parent")
                } else {
                    if (caseNames.containsKey(parent.lowercase(Locale.ROOT))) {
                        throw IllegalArgumentException("archive paths collide on case-insensitive systems: $parent")
                    }
                    val entry = RawEntry(parent, EMPTY, true, 0x41ed) // S_IFDIR | 0755
                    rawEntries.add(entry)
                    entryByName[parent] = entry
                    caseNames[parent.lowercase(Locale.ROOT)] = parent
                    placeholderDirs.add(parent)
                }
            }
        }

        fun permissions(path: Path, default: Int): Int {
            return try {
                (Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 0xfff
            } catch (_: Exception) {
                default
            }
        }

        fun walk(path: Path, name: String) {
            val normalized = path.toAbsolutePath().normalize()
            if (normalized == outPath) {
                excluded = true
                return
            }
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            parents(name)
            when {
                attrs.isSymbolicLink -> {
                    val target = Files.readSymbolicLink(path).toString()
                    add(name, "symlink", 0xa000 or permissions(path, 0x1ff), target.toByteArray(Charsets.UTF_8))
                }
                attrs.isDirectory -> {
                    add(name, "directory", 0x4000 or permissions(path, 0x1ed), EMPTY)
                    val children = Files.newDirectoryStream(path).use { stream -> stream.map { it }.sortedBy { it.fileName.toString() } }
                    for (child in children) walk(child, joinName(name, child.fileName.toString()))
                }
                attrs.isRegularFile -> {
                    add(name, "file", 0x8000 or permissions(path, 0x1a4), Files.readAllBytes(path))
                }
                else -> throw IllegalArgumentException("unsupported special file: $path")
            }
        }

        val paths = inputFiles.map { Path.of(it) }
        for (path in paths) {
            if (path.toAbsolutePath().normalize() == outPath) {
                throw IllegalArgumentException("output cannot also be an explicit input")
            }
        }
        val lowerSelf = selfName.lowercase(Locale.ROOT)

        if (paths.size == 1 && Files.isDirectory(paths[0], LinkOption.NOFOLLOW_LINKS)) {
            val children = Files.newDirectoryStream(paths[0]).use { stream -> stream.map { it }.sortedBy { it.fileName.toString() } }
            for (child in children) walk(child, archiveName(child.fileName.toString()))
        } else {
            for (path in paths) {
                val fileName = path.fileName?.toString() ?: path.toAbsolutePath().normalize().fileName.toString()
                walk(path, archiveName(fileName))
            }
        }
        // Check after the walk: the self member must not collide with an input member or directory.
        if (caseNames.containsKey(lowerSelf)) {
            throw IllegalArgumentException("source collides with reserved archive member: $selfName")
        }
        if (rawEntries.any { it.name.lowercase(Locale.ROOT).startsWith("$lowerSelf/") }) {
            throw IllegalArgumentException("reserved self member would replace a directory: $selfName")
        }

        if (debug) {
            println("[overlap] inputs: ${rawEntries.size} entries, self member: $selfName")
        }
        val archive = build(rawEntries, selfName)
        val output = Path.of(zipName)
        output.parent?.let { parent ->
            if (!Files.isDirectory(parent)) throw IllegalArgumentException("output directory does not exist: $parent")
        }
        Files.write(output, archive)
        println("[ZIP overlap quine] ${rawEntries.count { !it.isDir }} files, ${rawEntries.count { it.isDir }} directories")
        if (excluded) println("[ZIP overlap quine] excluded the output path from source traversal")
        println("[ZIP overlap quine] wrote $zipName: ${archive.size} bytes")
        println("[self] $selfName")
    }
}
