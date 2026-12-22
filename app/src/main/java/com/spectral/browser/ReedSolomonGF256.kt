package com.spectral.browser

import kotlin.math.max
import kotlin.math.min

/**
 * GF(256) Reed-Solomon FEC (Primitive poly 0x11D) + De-interleaver.
 * Exact 1:1 match with server_hyper.py (nsym = 16 or 24, max data per block = 200).
 */
class ReedSolomonGF256(val nsym: Int) {

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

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
    }

    private fun mul(x: Int, y: Int): Int {
        if (x == 0 || y == 0) return 0
        return gfExp[gfLog[x] + gfLog[y]]
    }

    private fun div(x: Int, y: Int): Int {
        if (x == 0) return 0
        return gfExp[(gfLog[x] + 255 - gfLog[y]) % 255]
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

    fun decodeBlock(codeword: ByteArray): Pair<ByteArray?, Int> {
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

        var cPoly = IntArray(nsym + 2)
        var bPoly = IntArray(nsym + 2)
        cPoly[0] = 1
        bPoly[0] = 1
        var cLen = 1
        var bLen = 1
        var L = 0
        var m = 1
        var bVal = 1

        for (k in 0 until nsym) {
            var d = synd[k]
            for (i in 1..L) {
                if (i < cLen) {
                    d = d xor mul(cPoly[i], synd[k - i])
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
        if (numErrs == 0 || numErrs * 2 > nsym) return Pair(null, -1)

        val errPos = IntArray(numErrs)
        var foundErrs = 0
        for (pos in 0 until n) {
            val power = n - 1 - pos
            val xInv = gfExp[(255 - power) % 255]
            if (evalLow(cPoly, cLen, xInv) == 0) {
                if (foundErrs >= numErrs) return Pair(null, -1)
                errPos[foundErrs++] = pos
            }
        }
        if (foundErrs != numErrs) return Pair(null, -1)

        val omega = IntArray(nsym)
        for (i in 0 until nsym) {
            for (j in 0 until cLen) {
                if (i + j < nsym) {
                    omega[i + j] = omega[i + j] xor mul(synd[i], cPoly[j])
                }
            }
        }

        val cPrimeLen = max(1, cLen - 1)
        val cPrime = IntArray(cPrimeLen)
        for (k in 0 until cLen - 1) {
            cPrime[k] = if (((k + 1) and 1) == 1) cPoly[k + 1] else 0
        }

        for (idx in 0 until foundErrs) {
            val pos = errPos[idx]
            val power = n - 1 - pos
            val xK = gfExp[power % 255]
            val xInv = gfExp[(255 - power) % 255]
            val den = evalLow(cPrime, cPrimeLen, xInv)
            if (den == 0) return Pair(null, -1)
            val num = mul(xK, evalLow(omega, nsym, xInv))
            msg[pos] = msg[pos] xor div(num, den)
        }

        for (i in 0 until nsym) {
            if (evalHigh(msg, gfExp[i]) != 0) return Pair(null, -1)
        }

        val out = ByteArray(n - nsym) { i -> msg[i].toByte() }
        return Pair(out, numErrs)
    }

    companion object {
        const val RS_MAX_DATA_PER_BLOCK = 200
        private val codecs = mapOf(
            16 to ReedSolomonGF256(16),
            24 to ReedSolomonGF256(24)
        )

        fun deinterleaveAndDecode(rawStream: ByteArray, origDataLen: Int, nsym: Int): Pair<ByteArray?, Int> {
            if (nsym == 0) {
                if (rawStream.size < origDataLen) return Pair(null, -1)
                return Pair(rawStream.copyOfRange(0, origDataLen), 0)
            }
            val rs = codecs[nsym] ?: ReedSolomonGF256(nsym)
            val blockDataLens = ArrayList<Int>()
            var rem = origDataLen
            while (rem > 0) {
                val k = min(RS_MAX_DATA_PER_BLOCK, rem)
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
            if (rawStream.size < totalCwBytes) return Pair(null, -1)

            val blocks = Array(blockCwLens.size) { i -> ByteArray(blockCwLens[i]) }
            var pos = 0
            for (col in 0 until maxLen) {
                for (bi in blockCwLens.indices) {
                    if (col < blockCwLens[bi]) {
                        blocks[bi][col] = rawStream[pos++]
                    }
                }
            }

            val out = ByteArray(origDataLen)
            var outPos = 0
            var totalFixed = 0
            for (blk in blocks) {
                val (dec, fixed) = rs.decodeBlock(blk)
                if (dec == null) return Pair(null, -1)
                dec.copyInto(out, outPos)
                outPos += dec.size
                totalFixed += fixed
            }
            return Pair(out, totalFixed)
        }
    }
}
