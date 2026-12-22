package com.spectral.browser

import kotlin.math.max
import kotlin.math.min

/**
 * GF(256) Reed-Solomon FEC (Primitive poly 0x11D) with:
 * - Systematic Encoder
 * - Errors-and-Erasures Decoder (2*t + e <= nsym)
 * - GMD Soft-Erasure Decoder (unlocks up to nsym-6 faded bytes per block!)
 * Exact 1:1 match with server_hyper.py (v2.0) and server_hyper_sdr.py (v2.1 HF-DRM).
 */
class ReedSolomonGF256(val nsym: Int) {

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)
    private val gen: IntArray

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) {
                x = x xor 0x11D
            }
        }
        for (i in 255 until 512) {
            gfExp[i] = gfExp[i - 255]
        }

        // Generator polynomial (high-degree-first): prod_{i=0}^{nsym-1} (x + alpha^i)
        var g = intArrayOf(1)
        for (i in 0 until nsym) {
            val ng = IntArray(g.size + 1)
            val a = gfExp[i]
            for (j in g.indices) {
                ng[j] = ng[j] xor g[j]
                ng[j + 1] = ng[j + 1] xor mul(g[j], a)
            }
            g = ng
        }
        gen = g
    }

    private fun mul(x: Int, y: Int): Int {
        if (x == 0 || y == 0) return 0
        return gfExp[gfLog[x] + gfLog[y]]
    }

    private fun div(x: Int, y: Int): Int {
        if (x == 0) return 0
        return gfExp[(gfLog[x] + 255 - gfLog[y]) % 255]
    }

    private fun polyMulLow(p: IntArray, pLen: Int, q: IntArray, qLen: Int): IntArray {
        val r = IntArray(pLen + qLen - 1)
        for (i in 0 until pLen) {
            val a = p[i]
            if (a != 0) {
                for (j in 0 until qLen) {
                    val b = q[j]
                    if (b != 0) {
                        r[i + j] = r[i + j] xor mul(a, b)
                    }
                }
            }
        }
        return r
    }

    private fun evalHigh(p: IntArray, x: Int): Int {
        var y = 0
        for (c in p) {
            y = mul(y, x) xor c
        }
        return y
    }

    private fun evalLow(p: IntArray, len: Int, x: Int): Int {
        var y = 0
        for (i in len - 1 downTo 0) {
            y = mul(y, x) xor p[i]
        }
        return y
    }

    fun encodeBlock(msg: ByteArray): ByteArray {
        val out = IntArray(msg.size + nsym)
        for (i in msg.indices) out[i] = msg[i].toInt() and 0xFF
        for (i in msg.indices) {
            val coef = out[i]
            if (coef != 0) {
                for (j in 1 until gen.size) {
                    out[i + j] = out[i + j] xor mul(gen[j], coef)
                }
            }
        }
        val res = ByteArray(msg.size + nsym)
        msg.copyInto(res, 0)
        for (i in msg.size until res.size) {
            res[i] = out[i].toByte()
        }
        return res
    }

    fun decodeBlock(codeword: ByteArray): Pair<ByteArray?, Int> {
        return decodeBlockWithErasures(codeword, null)
    }

    fun decodeBlockWithErasures(codeword: ByteArray, erasePos: IntArray?): Pair<ByteArray?, Int> {
        val n = codeword.size
        if (n <= nsym || n > 255) return Pair(null, -1)

        val msg = IntArray(n) { i -> codeword[i].toInt() and 0xFF }
        val synd = IntArray(nsym)
        var anyErr = false
        for (i in 0 until nsym) {
            val s = evalHigh(msg, gfExp[i])
            synd[i] = s
            if (s != 0) anyErr = true
        }
        if (!anyErr) {
            val out = ByteArray(n - nsym) { i -> msg[i].toByte() }
            return Pair(out, 0)
        }

        // Deduplicate & sort valid erasure positions
        val erList = if (erasePos != null && erasePos.isNotEmpty()) {
            erasePos.filter { it in 0 until n }.distinct().sorted().toIntArray()
        } else {
            IntArray(0)
        }
        val e = erList.size
        if (e > nsym) return Pair(null, -1)

        // 1. Erasure locator Lambda_E(x) = prod (1 + X_j * x)
        var lamE = intArrayOf(1)
        for (pos in erList) {
            val xj = gfExp[(n - 1 - pos) % 255]
            lamE = polyMulLow(lamE, lamE.size, intArrayOf(1, xj), 2)
        }

        // 2. Forney modified syndromes: T(x) = (S(x) * Lambda_E(x)) mod x^nsym
        val fullForney = polyMulLow(synd, nsym, lamE, lamE.size)
        val fsLen = nsym - e
        val fs = IntArray(fsLen) { i -> if (i + e < fullForney.size) fullForney[i + e] else 0 }

        // 3. Berlekamp-Massey on fs[0 .. fsLen-1]
        var cPoly = IntArray(nsym + 2)
        var bPoly = IntArray(nsym + 2)
        cPoly[0] = 1
        bPoly[0] = 1
        var cLen = 1
        var bLen = 1
        var L = 0
        var m = 1
        var bVal = 1

        for (k in 0 until fsLen) {
            var d = fs[k]
            for (i in 1..L) {
                if (i < cLen) {
                    d = d xor mul(cPoly[i], fs[k - i])
                }
            }
            if (d == 0) {
                m++
            } else {
                val tPoly = cPoly.copyOf()
                val tLen = cLen
                val coef = div(d, bVal)
                val need = max(cLen, bLen + m)
                for (i in 0 until bLen) {
                    cPoly[i + m] = cPoly[i + m] xor mul(coef, bPoly[i])
                }
                cLen = need
                if (2 * L <= k) {
                    L = k + 1 - L
                    bPoly = tPoly
                    bLen = tLen
                    bVal = d
                    m = 1
                } else {
                    m++
                }
            }
        }

        while (cLen > 1 && cPoly[cLen - 1] == 0) {
            cLen--
        }
        val numErrs = cLen - 1
        if (2 * numErrs + e > nsym) return Pair(null, -1)

        // 4. Chien search for unknown error positions
        val errPos = IntArray(numErrs)
        var foundErrs = 0
        if (numErrs > 0) {
            for (pos in 0 until n) {
                val power = n - 1 - pos
                val xInv = gfExp[(255 - power) % 255]
                if (evalLow(cPoly, cLen, xInv) == 0) {
                    if (foundErrs >= numErrs) return Pair(null, -1)
                    errPos[foundErrs++] = pos
                }
            }
            if (foundErrs != numErrs) return Pair(null, -1)
        }

        // 5. Combined locator Psi(x)
        val allPosSet = LinkedHashSet<Int>(e + numErrs)
        for (p in erList) allPosSet.add(p)
        for (p in errPos) allPosSet.add(p)
        val allPos = allPosSet.sorted().toIntArray()

        var psi = polyMulLow(lamE, lamE.size, cPoly, cLen)
        if (allPos.size != e + numErrs) {
            psi = intArrayOf(1)
            for (pos in allPos) {
                val xj = gfExp[(n - 1 - pos) % 255]
                psi = polyMulLow(psi, psi.size, intArrayOf(1, xj), 2)
            }
        }
        var psiLen = psi.size
        while (psiLen > 1 && psi[psiLen - 1] == 0) psiLen--

        val omegaFull = polyMulLow(synd, nsym, psi, psiLen)
        val omega = IntArray(nsym) { i -> if (i < omegaFull.size) omegaFull[i] else 0 }

        val psiPrimeLen = max(1, psiLen - 1)
        val psiPrime = IntArray(psiPrimeLen)
        for (k in 0 until psiLen - 1) {
            psiPrime[k] = if (((k + 1) and 1) == 1) psi[k + 1] else 0
        }

        var fixedCnt = 0
        for (pos in allPos) {
            val power = n - 1 - pos
            val xK = gfExp[power % 255]
            val xInv = gfExp[(255 - power) % 255]
            val den = evalLow(psiPrime, psiPrimeLen, xInv)
            if (den == 0) return Pair(null, -1)
            val mag = div(mul(xK, evalLow(omega, nsym, xInv)), den)
            if (mag != 0) {
                msg[pos] = msg[pos] xor mag
                fixedCnt++
            }
        }

        for (i in 0 until nsym) {
            if (evalHigh(msg, gfExp[i]) != 0) return Pair(null, -1)
        }

        val out = ByteArray(n - nsym) { i -> msg[i].toByte() }
        return Pair(out, fixedCnt)
    }

    /**
     * Generalized Minimum Distance (GMD) soft-assisted erasure RS decoding.
     * Returns Triple(decodedBytes?, fixedCount, erasedCount).
     */
    fun decodeBlockGmd(codeword: ByteArray, rel: DoubleArray?): Triple<ByteArray?, Int, Int> {
        val (d0, f0) = decodeBlockWithErasures(codeword, null)
        if (d0 != null) return Triple(d0, f0, 0)
        if (rel == null || rel.size != codeword.size) return Triple(null, -1, 0)

        val order = IntArray(codeword.size) { it }
        // Simple insertion/selection sort on <=255 indices (fast & zero boxing overhead)
        for (i in 1 until order.size) {
            val key = order[i]
            val kv = rel[key]
            var j = i - 1
            while (j >= 0 && rel[order[j]] > kv) {
                order[j + 1] = order[j]
                j--
            }
            order[j + 1] = key
        }

        val maxE = max(0, nsym - 6) // Keep >= 6 parity bytes for ultra-low miscorrection risk
        var e = 4
        while (e <= maxE) {
            val erPos = IntArray(min(e, order.size)) { idx -> order[idx] }
            val (dec, fixed) = decodeBlockWithErasures(codeword, erPos)
            if (dec != null) return Triple(dec, fixed, e)
            e += 2
        }
        return Triple(null, -1, 0)
    }

    companion object {
        const val RS_MAX_DATA_PER_BLOCK = 200
        const val HF_RS_MAX_DATA_PER_BLOCK = 100

        private val codecs = mapOf(
            16 to ReedSolomonGF256(16),
            24 to ReedSolomonGF256(24),
            32 to ReedSolomonGF256(32),
            48 to ReedSolomonGF256(48)
        )

        fun getCodec(nsym: Int): ReedSolomonGF256 = codecs[nsym] ?: ReedSolomonGF256(nsym)

        fun encodeInterleaved(data: ByteArray, nsym: Int, maxData: Int = RS_MAX_DATA_PER_BLOCK): ByteArray {
            if (nsym == 0) return data
            val rs = getCodec(nsym)
            val blocks = ArrayList<ByteArray>()
            var pos = 0
            while (pos < data.size) {
                val end = min(data.size, pos + maxData)
                blocks.add(rs.encodeBlock(data.copyOfRange(pos, end)))
                pos = end
            }
            var maxLen = 0
            var totalLen = 0
            for (b in blocks) {
                if (b.size > maxLen) maxLen = b.size
                totalLen += b.size
            }
            val out = ByteArray(totalLen)
            var outPos = 0
            for (col in 0 until maxLen) {
                for (blk in blocks) {
                    if (col < blk.size) out[outPos++] = blk[col]
                }
            }
            return out
        }

        fun deinterleaveAndDecode(rawStream: ByteArray, origDataLen: Int, nsym: Int): Pair<ByteArray?, Int> {
            val (dec, fixed, _) = deinterleaveAndDecodeGmd(rawStream, null, origDataLen, nsym, RS_MAX_DATA_PER_BLOCK)
            return Pair(dec, fixed)
        }

        fun deinterleaveAndDecodeGmd(
            rawStream: ByteArray,
            relArr: DoubleArray?,
            origDataLen: Int,
            nsym: Int,
            maxData: Int = HF_RS_MAX_DATA_PER_BLOCK
        ): Triple<ByteArray?, Int, Int> {
            if (nsym == 0) {
                if (rawStream.size < origDataLen) return Triple(null, -1, 0)
                return Triple(rawStream.copyOfRange(0, origDataLen), 0, 0)
            }
            val rs = getCodec(nsym)
            val blockDataLens = ArrayList<Int>()
            var rem = origDataLen
            while (rem > 0) {
                val k = min(maxData, rem)
                blockDataLens.add(k)
                rem -= k
            }
            val blockCwLens = IntArray(blockDataLens.size) { i -> blockDataLens[i] + nsym }
            var totalCwBytes = 0
            var maxLen = 0
            for (L in blockCwLens) {
                totalCwBytes += L
                if (L > maxLen) maxLen = L
            }
            if (rawStream.size < totalCwBytes) return Triple(null, -1, 0)

            val blocks = Array(blockCwLens.size) { i -> ByteArray(blockCwLens[i]) }
            val rels = if (relArr != null && relArr.size >= totalCwBytes) {
                Array(blockCwLens.size) { i -> DoubleArray(blockCwLens[i]) }
            } else null

            var pos = 0
            for (col in 0 until maxLen) {
                for (bi in blockCwLens.indices) {
                    if (col < blockCwLens[bi]) {
                        blocks[bi][col] = rawStream[pos]
                        if (rels != null && relArr != null) {
                            rels[bi][col] = relArr[pos]
                        }
                        pos++
                    }
                }
            }

            val out = ByteArray(origDataLen)
            var outPos = 0
            var totalFixed = 0
            var totalErased = 0
            for (bi in blocks.indices) {
                val rBlk = rels?.get(bi)
                val (dec, fixed, erased) = rs.decodeBlockGmd(blocks[bi], rBlk)
                if (dec == null) return Triple(null, -1, 0)
                dec.copyInto(out, outPos)
                outPos += dec.size
                totalFixed += fixed
                totalErased += erased
            }
            return Triple(out, totalFixed, totalErased)
        }
    }
}
