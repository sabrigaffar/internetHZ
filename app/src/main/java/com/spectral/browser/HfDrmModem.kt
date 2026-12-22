package com.spectral.browser

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object HfDrmProtocol {
    const val HF_FFT = 256
    const val HF_CP = 64
    const val HF_SYM = HF_FFT + HF_CP // 320 samples = 26.67 ms @ 12 kHz
    const val MAGIC_HF = 0x46         // 'F' = HF-DRM Rugged Mode

    const val MODE_BPSK = 0
    const val MODE_QPSK = 1
    const val MODE_16QAM = 2

    const val PKT_DELTA_STREAM = 0x03

    val ALL_SIGNED: IntArray
    val ALL_FFT: IntArray
    val PILOT_FFT: IntArray
    val DATA_FFT: IntArray
    val CE_REF_RE = DoubleArray(HF_FFT)
    val CE_REF_IM = DoubleArray(HF_FFT)
    val HF_SCALE: Double

    // Precomputed 44-tap LMMSE Channel Estimator Matrix P2D (144 x 48)
    val P2D_RE = Array(144) { DoubleArray(48) }
    val P2D_IM = Array(144) { DoubleArray(48) }

    val PAM2 = doubleArrayOf(-1.0, 1.0)
    val PAM4 = doubleArrayOf(-3.0, -1.0, 3.0, 1.0)

    init {
        val allS = ArrayList<Int>(192)
        for (b in -98..-3) allS.add(b)
        for (b in 3..98) allS.add(b)
        ALL_SIGNED = allS.toIntArray()
        ALL_FFT = IntArray(ALL_SIGNED.size) { i -> ((ALL_SIGNED[i] % HF_FFT) + HF_FFT) % HF_FFT }

        val pilots = ArrayList<Int>(48)
        val rawData = ArrayList<Int>(144)
        for (i in ALL_SIGNED.indices) {
            if (i % 4 == 2) pilots.add(ALL_FFT[i]) else rawData.add(ALL_FFT[i])
        }
        PILOT_FFT = pilots.toIntArray()
        DATA_FFT = IntArray(144) { k -> rawData[(k * 53) % 144] }

        // Exact unsigned 32-bit LCG matching server_hyper_sdr.py _lcg_seq(0xCAFEBABE, 256)
        var x = 0xCAFEBABEL
        val ceR = LongArray(HF_FFT)
        for (i in 0 until HF_FFT) {
            x = (1664525L * x + 1013904223L) and 0xFFFFFFFFL
            ceR[i] = x
        }
        for (idx in ALL_FFT.indices) {
            val b = ALL_FFT[idx]
            val flip = if ((ceR[b] and 1L) != 0L) PI else 0.0
            val phi = PI * (idx.toDouble() * idx.toDouble()) / ALL_FFT.size.toDouble() + flip
            CE_REF_RE[b] = cos(phi)
            CE_REF_IM[b] = sin(phi)
        }
        HF_SCALE = HF_FFT.toDouble() / (sqrt(ALL_FFT.size.toDouble()) * 2.9)

        buildLmmseMatrix()
    }

    private fun buildLmmseMatrix() {
        val nTaps = 44
        val nPilots = 48
        val reg = 0.08

        val fpRe = Array(nPilots) { p -> DoubleArray(nTaps) { l -> cos(-2.0 * PI * PILOT_FFT[p] * l / HF_FFT.toDouble()) } }
        val fpIm = Array(nPilots) { p -> DoubleArray(nTaps) { l -> sin(-2.0 * PI * PILOT_FFT[p] * l / HF_FFT.toDouble()) } }

        val aRe = Array(nTaps) { DoubleArray(nTaps) }
        val aIm = Array(nTaps) { DoubleArray(nTaps) }
        val bRe = Array(nTaps) { DoubleArray(nPilots) }
        val bIm = Array(nTaps) { DoubleArray(nPilots) }

        for (i in 0 until nTaps) {
            for (p in 0 until nPilots) {
                bRe[i][p] = fpRe[p][i]
                bIm[i][p] = -fpIm[p][i]
            }
            for (j in 0 until nTaps) {
                var sr = 0.0
                var si = 0.0
                for (p in 0 until nPilots) {
                    val ar = fpRe[p][i]; val ai = -fpIm[p][i]
                    val br = fpRe[p][j]; val bi = fpIm[p][j]
                    sr += ar * br - ai * bi
                    si += ar * bi + ai * br
                }
                if (i == j) sr += reg
                aRe[i][j] = sr
                aIm[i][j] = si
            }
        }

        // Gauss-Jordan elimination with partial pivoting
        for (col in 0 until nTaps) {
            var piv = col
            var maxMag = aRe[col][col] * aRe[col][col] + aIm[col][col] * aIm[col][col]
            for (r in col + 1 until nTaps) {
                val m = aRe[r][col] * aRe[r][col] + aIm[r][col] * aIm[r][col]
                if (m > maxMag) {
                    maxMag = m
                    piv = r
                }
            }
            if (piv != col) {
                val trA = aRe[col]; aRe[col] = aRe[piv]; aRe[piv] = trA
                val tiA = aIm[col]; aIm[col] = aIm[piv]; aIm[piv] = tiA
                val trB = bRe[col]; bRe[col] = bRe[piv]; bRe[piv] = trB
                val tiB = bIm[col]; bIm[col] = bIm[piv]; bIm[piv] = tiB
            }

            val pr = aRe[col][col]; val pi = aIm[col][col]
            val invD = 1.0 / (pr * pr + pi * pi + 1e-18)
            for (j in col until nTaps) {
                val xr = aRe[col][j]; val xi = aIm[col][j]
                aRe[col][j] = (xr * pr + xi * pi) * invD
                aIm[col][j] = (xi * pr - xr * pi) * invD
            }
            for (j in 0 until nPilots) {
                val xr = bRe[col][j]; val xi = bIm[col][j]
                bRe[col][j] = (xr * pr + xi * pi) * invD
                bIm[col][j] = (xi * pr - xr * pi) * invD
            }

            for (r in 0 until nTaps) {
                if (r == col) continue
                val fr = aRe[r][col]; val fi = aIm[r][col]
                if (fr == 0.0 && fi == 0.0) continue
                for (j in col until nTaps) {
                    aRe[r][j] -= fr * aRe[col][j] - fi * aIm[col][j]
                    aIm[r][j] -= fr * aIm[col][j] + fi * aRe[col][j]
                }
                for (j in 0 until nPilots) {
                    bRe[r][j] -= fr * bRe[col][j] - fi * bIm[col][j]
                    bIm[r][j] -= fr * bIm[col][j] + fi * bRe[col][j]
                }
            }
        }

        // P2D = F_d @ B  (144 x 48)
        for (d in 0 until 144) {
            val binD = DATA_FFT[d]
            for (p in 0 until nPilots) {
                var sr = 0.0
                var si = 0.0
                for (l in 0 until nTaps) {
                    val ang = -2.0 * PI * binD * l / HF_FFT.toDouble()
                    val dr = cos(ang); val di = sin(ang)
                    val br = bRe[l][p]; val bi = bIm[l][p]
                    sr += dr * br - di * bi
                    si += dr * bi + di * br
                }
                P2D_RE[d][p] = sr
                P2D_IM[d][p] = si
            }
        }
    }

    fun modeName(mode: Int): String = when (mode) {
        MODE_BPSK -> "BPSK (5.4k)"
        MODE_QPSK -> "QPSK (10.8k)"
        MODE_16QAM -> "16-QAM (21.6k)"
        else -> "Unknown"
    }

    fun pam4Demap(v: Double): Int = when {
        v < -2.0 -> 0
        v < 0.0 -> 1
        v < 2.0 -> 3
        else -> 2
    }
}

data class IqBuffer(val re: FloatArray, val im: FloatArray)

object HfDrmModulator {
    private val fft = ComplexFft256()

    private fun ifftWithCp(specRe: DoubleArray, specIm: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val wRe = specRe.copyOf()
        val wIm = specIm.copyOf()
        fft.ifftInPlace(wRe, wIm)
        val outRe = DoubleArray(HfDrmProtocol.HF_SYM)
        val outIm = DoubleArray(HfDrmProtocol.HF_SYM)
        val sc = HfDrmProtocol.HF_SCALE
        for (i in 0 until HfDrmProtocol.HF_CP) {
            val src = HfDrmProtocol.HF_FFT - HfDrmProtocol.HF_CP + i
            outRe[i] = wRe[src] * sc
            outIm[i] = wIm[src] * sc
        }
        for (i in 0 until HfDrmProtocol.HF_FFT) {
            outRe[HfDrmProtocol.HF_CP + i] = wRe[i] * sc
            outIm[HfDrmProtocol.HF_CP + i] = wIm[i] * sc
        }
        for (i in 0 until 6) {
            val env = i / 5.0
            outRe[i] *= env; outIm[i] *= env
            val endI = HfDrmProtocol.HF_SYM - 1 - i
            outRe[endI] *= env; outIm[endI] *= env
        }
        return Pair(outRe, outIm)
    }

    fun synthBurst(
        mode: Int,
        pktType: Int,
        streamId: Int,
        seqIdx: Int,
        totalChunks: Int,
        flags: Int,
        payload: ByteArray,
        rsNsym: Int = 48
    ): IqBuffer {
        val hdr = ByteArray(15)
        hdr[0] = HfDrmProtocol.MAGIC_HF.toByte()
        hdr[1] = mode.toByte()
        hdr[2] = pktType.toByte()
        hdr[3] = ((streamId ushr 8) and 0xFF).toByte()
        hdr[4] = (streamId and 0xFF).toByte()
        hdr[5] = ((seqIdx ushr 8) and 0xFF).toByte()
        hdr[6] = (seqIdx and 0xFF).toByte()
        hdr[7] = ((totalChunks ushr 8) and 0xFF).toByte()
        hdr[8] = (totalChunks and 0xFF).toByte()
        hdr[9] = ((payload.size ushr 8) and 0xFF).toByte()
        hdr[10] = (payload.size and 0xFF).toByte()
        hdr[11] = flags.toByte()
        hdr[12] = rsNsym.toByte()
        val hCrc = HyperProtocol.crc16Ccitt(hdr, 13)
        hdr[13] = ((hCrc ushr 8) and 0xFF).toByte()
        hdr[14] = (hCrc and 0xFF).toByte()

        // Preamble: CP=64 + 3x CE (256) = 832 samples
        val ceRe = HfDrmProtocol.CE_REF_RE.copyOf()
        val ceIm = HfDrmProtocol.CE_REF_IM.copyOf()
        fft.ifftInPlace(ceRe, ceIm)
        val sc = HfDrmProtocol.HF_SCALE
        val preLen = HfDrmProtocol.HF_CP + 3 * HfDrmProtocol.HF_FFT
        val preRe = DoubleArray(preLen)
        val preIm = DoubleArray(preLen)
        for (i in 0 until HfDrmProtocol.HF_CP) {
            val s = HfDrmProtocol.HF_FFT - HfDrmProtocol.HF_CP + i
            preRe[i] = ceRe[s] * sc; preIm[i] = ceIm[s] * sc
        }
        for (c in 0 until 3) {
            val off = HfDrmProtocol.HF_CP + c * HfDrmProtocol.HF_FFT
            for (i in 0 until HfDrmProtocol.HF_FFT) {
                preRe[off + i] = ceRe[i] * sc; preIm[off + i] = ceIm[i] * sc
            }
        }
        for (i in 0 until 6) {
            val env = i / 5.0
            preRe[i] *= env; preIm[i] *= env
            preRe[preLen - 1 - i] *= env; preIm[preLen - 1 - i] *= env
        }

        // Data payload + CRC16 + RS-48 Interleaved
        val dataWithCrc = ByteArray(payload.size + 2)
        payload.copyInto(dataWithCrc, 0)
        val pCrc = HyperProtocol.crc16Ccitt(payload, payload.size)
        dataWithCrc[payload.size] = ((pCrc ushr 8) and 0xFF).toByte()
        dataWithCrc[payload.size + 1] = (pCrc and 0xFF).toByte()

        val coded = ReedSolomonGF256.encodeInterleaved(dataWithCrc, rsNsym, ReedSolomonGF256.HF_RS_MAX_DATA_PER_BLOCK)
        val bpb = when (mode) {
            HfDrmProtocol.MODE_BPSK -> 1
            HfDrmProtocol.MODE_QPSK -> 2
            else -> 4
        }
        val bpsym = (144 * bpb) / 8
        val nSyms = (coded.size + bpsym - 1) / bpsym
        val padded = ByteArray(nSyms * bpsym)
        coded.copyInto(padded, 0)

        val totalLen = preLen + (3 + nSyms) * HfDrmProtocol.HF_SYM
        val outRe = DoubleArray(totalLen)
        val outIm = DoubleArray(totalLen)
        preRe.copyInto(outRe, 0)
        preIm.copyInto(outIm, 0)
        var writePos = preLen

        val spRe = DoubleArray(HfDrmProtocol.HF_FFT)
        val spIm = DoubleArray(HfDrmProtocol.HF_FFT)

        // 3 Header diversity symbols
        for (rep in 0 until 3) {
            spRe.fill(0.0); spIm.fill(0.0)
            for (pb in HfDrmProtocol.PILOT_FFT) {
                spRe[pb] = HfDrmProtocol.CE_REF_RE[pb]
                spIm[pb] = HfDrmProtocol.CE_REF_IM[pb]
            }
            val shift = (rep * 48) % 144
            for (bi in 0 until 120) {
                val bit = ((hdr[bi ushr 3].toInt() and 0xFF) ushr (7 - (bi and 7))) and 1
                val sgn = if (bit == 1) 1.0 else -1.0
                val b = HfDrmProtocol.DATA_FFT[(bi + shift) % 144]
                spRe[b] = HfDrmProtocol.CE_REF_RE[b] * sgn
                spIm[b] = HfDrmProtocol.CE_REF_IM[b] * sgn
            }
            for (bi in 120 until 144) {
                val b = HfDrmProtocol.DATA_FFT[(bi + shift) % 144]
                spRe[b] = HfDrmProtocol.CE_REF_RE[b]
                spIm[b] = HfDrmProtocol.CE_REF_IM[b]
            }
            val (sR, sI) = ifftWithCp(spRe, spIm)
            sR.copyInto(outRe, writePos); sI.copyInto(outIm, writePos)
            writePos += HfDrmProtocol.HF_SYM
        }

        // Data symbols
        fun getBit(bitIdx: Int): Int {
            val bVal = padded[bitIdx ushr 3].toInt() and 0xFF
            return (bVal ushr (7 - (bitIdx and 7))) and 1
        }
        var bp = 0
        for (s in 0 until nSyms) {
            spRe.fill(0.0); spIm.fill(0.0)
            for (pb in HfDrmProtocol.PILOT_FFT) {
                spRe[pb] = HfDrmProtocol.CE_REF_RE[pb]
                spIm[pb] = HfDrmProtocol.CE_REF_IM[pb]
            }
            when (mode) {
                HfDrmProtocol.MODE_BPSK -> {
                    for (b in HfDrmProtocol.DATA_FFT) {
                        val sgn = if (getBit(bp++) == 1) 1.0 else -1.0
                        spRe[b] = HfDrmProtocol.CE_REF_RE[b] * sgn
                        spIm[b] = HfDrmProtocol.CE_REF_IM[b] * sgn
                    }
                }
                HfDrmProtocol.MODE_QPSK -> {
                    val invS = 1.0 / sqrt(2.0)
                    for (b in HfDrmProtocol.DATA_FFT) {
                        val cr = HfDrmProtocol.PAM2[getBit(bp++)] * invS
                        val ci = HfDrmProtocol.PAM2[getBit(bp++)] * invS
                        val er = HfDrmProtocol.CE_REF_RE[b]; val ei = HfDrmProtocol.CE_REF_IM[b]
                        spRe[b] = cr * er - ci * ei
                        spIm[b] = cr * ei + ci * er
                    }
                }
                else -> {
                    val invS = 1.0 / sqrt(10.0)
                    for (b in HfDrmProtocol.DATA_FFT) {
                        val bi = (getBit(bp++) shl 1) or getBit(bp++)
                        val bq = (getBit(bp++) shl 1) or getBit(bp++)
                        val cr = HfDrmProtocol.PAM4[bi] * invS
                        val ci = HfDrmProtocol.PAM4[bq] * invS
                        val er = HfDrmProtocol.CE_REF_RE[b]; val ei = HfDrmProtocol.CE_REF_IM[b]
                        spRe[b] = cr * er - ci * ei
                        spIm[b] = cr * ei + ci * er
                    }
                }
            }
            val (sR, sI) = ifftWithCp(spRe, spIm)
            sR.copyInto(outRe, writePos); sI.copyInto(outIm, writePos)
            writePos += HfDrmProtocol.HF_SYM
        }

        var peak = 1e-9
        for (i in 0 until totalLen) {
            val m = hypot(outRe[i], outIm[i])
            if (m > peak) peak = m
        }
        val norm = if (peak > 0.95) 0.95 / peak else 1.0
        val fRe = FloatArray(totalLen) { i -> (outRe[i] * norm).toFloat() }
        val fIm = FloatArray(totalLen) { i -> (outIm[i] * norm).toFloat() }
        return IqBuffer(fRe, fIm)
    }

    /**
     * On-phone ITU-R F.1487 Watterson 2-Path F2 Ionosphere Simulator + Live KiwiSDR/RTL Noise Mixer!
     */
    fun applyWattersonIonosphere(
        tx: IqBuffer,
        fsHz: Double,
        profile: String,
        cfoHz: Double,
        realNoise: IqBuffer?,
        snrDb: Double,
        rng: Random
    ): IqBuffer {
        val (delaySec, dopplerHz, path2Amp) = when (profile) {
            "quiet" -> Triple(0.0005, 0.12, 0.35)
            "disturbed" -> Triple(0.0022, 1.20, 0.72)
            else -> Triple(0.0015, 0.60, 0.55)
        }
        val lead = 1200
        val tail = 1200
        val n = lead + tx.re.size + tail
        val sRe = DoubleArray(n)
        val sIm = DoubleArray(n)
        for (i in tx.re.indices) {
            sRe[lead + i] = tx.re[i].toDouble()
            sIm[lead + i] = tx.im[i].toDouble()
        }

        fun genTap(fD: Double, amp: Double): Pair<DoubleArray, DoubleArray> {
            val kW = 10
            val fdArr = DoubleArray(kW) { fD * cos(rng.nextDouble() * 2.0 * PI) }
            val phArr = DoubleArray(kW) { rng.nextDouble() * 2.0 * PI }
            val tRe = DoubleArray(n)
            val tIm = DoubleArray(n)
            var pSq = 0.0
            for (i in 0 until n) {
                val t = i / fsHz
                var r = 0.0; var im = 0.0
                for (w in 0 until kW) {
                    val ang = 2.0 * PI * fdArr[w] * t + phArr[w]
                    r += cos(ang); im += sin(ang)
                }
                tRe[i] = r; tIm[i] = im
                pSq += r * r + im * im
            }
            val sc = amp / (sqrt(pSq / n) + 1e-12)
            for (i in 0 until n) { tRe[i] *= sc; tIm[i] *= sc }
            return Pair(tRe, tIm)
        }

        val (f1r, f1i) = genTap(dopplerHz, 0.35)
        val (h2r, h2i) = genTap(dopplerHz, path2Amp)
        val dSamp = max(1, (delaySec * fsHz).toInt())

        val yRe = DoubleArray(n)
        val yIm = DoubleArray(n)
        for (i in 0 until n) {
            val t = i / fsHz
            val ang1 = 0.3 + 2.0 * PI * (0.25 * dopplerHz) * t
            val h1r = 0.75 * cos(ang1) + f1r[i]
            val h1i = 0.75 * sin(ang1) + f1i[i]
            var yr = h1r * sRe[i] - h1i * sIm[i]
            var yi = h1r * sIm[i] + h1i * sRe[i]
            if (i >= dSamp) {
                val sr2 = sRe[i - dSamp]; val si2 = sIm[i - dSamp]
                yr += h2r[i] * sr2 - h2i[i] * si2
                yi += h2r[i] * si2 + h2i[i] * sr2
            }
            yRe[i] = yr; yIm[i] = yi
        }

        var txSq = 0.0
        for (i in tx.re.indices) txSq += tx.re[i] * tx.re[i] + tx.im[i] * tx.im[i]
        val txRms = sqrt(txSq / max(1, tx.re.size)) + 1e-12

        var ySq = 0.0
        for (i in tx.re.indices) {
            val r = yRe[lead + i]; val im = yIm[lead + i]
            ySq += r * r + im * im
        }
        val gain = txRms / (sqrt(ySq / max(1, tx.re.size)) + 1e-12)

        for (i in 0 until n) {
            val t = i / fsHz
            val ang = 2.0 * PI * cfoHz * t
            val c = cos(ang); val s = sin(ang)
            val r = yRe[i] * gain; val im = yIm[i] * gain
            yRe[i] = r * c - im * s
            yIm[i] = r * s + im * c
        }

        val targetNoiseRms = txRms / Math.pow(10.0, snrDb / 20.0)
        val outRe = FloatArray(n)
        val outIm = FloatArray(n)

        if (realNoise != null && realNoise.re.size > 1024) {
            val nr = realNoise.re
            val ni = realNoise.im
            val off = if (nr.size > n) rng.nextInt(nr.size - n) else 0
            var mRe = 0.0; var mIm = 0.0
            for (i in 0 until n) {
                val idx = (off + i) % nr.size
                mRe += nr[idx]; mIm += ni[idx]
            }
            mRe /= n; mIm /= n
            var nSq = 0.0
            for (i in 0 until n) {
                val idx = (off + i) % nr.size
                val dr = nr[idx] - mRe; val di = ni[idx] - mIm
                nSq += dr * dr + di * di
            }
            val nScale = targetNoiseRms / (sqrt(nSq / n) + 1e-12)
            for (i in 0 until n) {
                val idx = (off + i) % nr.size
                outRe[i] = (yRe[i] + (nr[idx] - mRe) * nScale).toFloat()
                outIm[i] = (yIm[i] + (ni[idx] - mIm) * nScale).toFloat()
            }
        } else {
            val nStd = targetNoiseRms / sqrt(2.0)
            for (i in 0 until n) {
                outRe[i] = (yRe[i] + rng.nextGaussian() * nStd).toFloat()
                outIm[i] = (yIm[i] + rng.nextGaussian() * nStd).toFloat()
            }
            // Inject 8 synthetic QRN lightning spikes
            for (k in 0 until 8) {
                val sp = lead + rng.nextInt(max(10, tx.re.size - 10))
                outRe[sp] += (2.4 * txRms).toFloat()
                outIm[sp] += (2.0 * txRms).toFloat()
            }
        }
        return IqBuffer(outRe, outIm)
    }
}

interface HfDrmListener {
    fun onHfPacket(
        mode: Int,
        pktType: Int,
        streamId: Int,
        seqIdx: Int,
        totalChunks: Int,
        flags: Int,
        payload: ByteArray,
        rsFixed: Int,
        rsErased: Int,
        evmDb: Double,
        cfoNorm: Double
    )
}

class HfDrmDemodulator(
    private val listener: HfDrmListener,
    private val maxIntCfoBins: Int = 8
) {
    private val fft = ComplexFft256()
    private var bufRe = DoubleArray(16384)
    private var bufIm = DoubleArray(16384)
    private var bufLen = 0

    private enum class State { SEARCH, DECODE }
    private var state = State.SEARCH
    private var coarsePos = 0
    private var fracCfo = 0.0
    private val timingShift = 12

    private fun compact(consume: Int) {
        val c = min(bufLen, max(0, consume))
        if (c <= 0) return
        val rem = bufLen - c
        if (rem > 0) {
            bufRe.copyInto(bufRe, 0, c, bufLen)
            bufIm.copyInto(bufIm, 0, c, bufLen)
        }
        bufLen = rem
    }

    private fun medianOfMags(re: DoubleArray, im: DoubleArray, off: Int, len: Int): Double {
        val mags = DoubleArray(len) { i -> hypot(re[off + i], im[off + i]) }
        mags.sort()
        return mags[len / 2]
    }

    private fun blankQrnAdaptive(
        srcRe: DoubleArray,
        srcIm: DoubleArray,
        off: Int,
        len: Int,
        mult: Double
    ): Triple<DoubleArray, DoubleArray, Double> {
        val med = medianOfMags(srcRe, srcIm, off, len) + 1e-12
        val thr = mult * 1.20 * med
        val oRe = DoubleArray(len)
        val oIm = DoubleArray(len)
        var clipped = 0
        for (i in 0 until len) {
            val r = srcRe[off + i]; val im = srcIm[off + i]
            if (hypot(r, im) > thr) {
                oRe[i] = 0.0; oIm[i] = 0.0; clipped++
            } else {
                oRe[i] = r; oIm[i] = im
            }
        }
        val pen = max(0.05, 1.0 - 4.0 * (clipped.toDouble() / len.toDouble()))
        return Triple(oRe, oIm, pen)
    }

    private fun equalizeFromPilots(
        yRe: DoubleArray,
        yIm: DoubleArray,
        hpRe: DoubleArray,
        hpIm: DoubleArray,
        pen: Double,
        outEqRe: DoubleArray,
        outEqIm: DoubleArray,
        outW: DoubleArray
    ) {
        val dataFft = HfDrmProtocol.DATA_FFT
        for (d in 0 until 144) {
            val rowR = HfDrmProtocol.P2D_RE[d]
            val rowI = HfDrmProtocol.P2D_IM[d]
            var hr = 0.0; var hi = 0.0
            for (p in 0 until 48) {
                val pr = rowR[p]; val pi = rowI[p]
                val qr = hpRe[p]; val qi = hpIm[p]
                hr += pr * qr - pi * qi
                hi += pr * qi + pi * qr
            }
            val b = dataFft[d]
            val cr = HfDrmProtocol.CE_REF_RE[b]; val ci = HfDrmProtocol.CE_REF_IM[b]
            val er = hr * cr - hi * ci
            val ei = hr * ci + hi * cr
            val hPow = hr * hr + hi * hi
            val den = hPow + 1e-6
            val yr = yRe[b]; val yi = yIm[b]
            outEqRe[d] = (yr * er + yi * ei) / den
            outEqIm[d] = (yi * er - yr * ei) / den
            outW[d] = hPow * pen
        }
    }

    private enum class Status { NEED_MORE, OK, BAD_HEADER, FEC_FAIL, CRC_FAIL }

    private fun tryDecode(sigRe: DoubleArray, sigIm: DoubleArray, sigLen: Int, ce1Start: Int, totCfo: Double): Pair<Status, Int> {
        if (ce1Start < 0) return Pair(Status.BAD_HEADER, 0)
        val hdrStart = ce1Start + 3 * HfDrmProtocol.HF_FFT
        if (hdrStart + 3 * HfDrmProtocol.HF_SYM > sigLen) return Pair(Status.NEED_MORE, 0)

        fun fftSym(start: Int): Triple<DoubleArray, DoubleArray, Double> {
            val (wR, wI, pen) = blankQrnAdaptive(sigRe, sigIm, start, HfDrmProtocol.HF_FFT, 3.5)
            fft.fftInPlace(wR, wI)
            return Triple(wR, wI, pen)
        }

        val yHdrR = Array(3) { DoubleArray(0) }
        val yHdrI = Array(3) { DoubleArray(0) }
        val penH = DoubleArray(3)
        val hpHdrR = Array(3) { DoubleArray(48) }
        val hpHdrI = Array(3) { DoubleArray(48) }

        for (rep in 0 until 3) {
            val (yr, yi, pen) = fftSym(hdrStart + rep * HfDrmProtocol.HF_SYM + HfDrmProtocol.HF_CP)
            yHdrR[rep] = yr; yHdrI[rep] = yi; penH[rep] = pen
            for (p in 0 until 48) {
                val pb = HfDrmProtocol.PILOT_FFT[p]
                val cr = HfDrmProtocol.CE_REF_RE[pb]; val ci = HfDrmProtocol.CE_REF_IM[pb]
                hpHdrR[rep][p] = yr[pb] * cr + yi[pb] * ci
                hpHdrI[rep][p] = yi[pb] * cr - yr[pb] * ci
            }
        }

        val soft = DoubleArray(120)
        val hpSmR = DoubleArray(48); val hpSmI = DoubleArray(48)
        val eqR = DoubleArray(144); val eqI = DoubleArray(144); val eqW = DoubleArray(144)

        for (rep in 0 until 3) {
            for (p in 0 until 48) {
                when (rep) {
                    0 -> {
                        hpSmR[p] = 0.7 * hpHdrR[0][p] + 0.3 * hpHdrR[1][p]
                        hpSmI[p] = 0.7 * hpHdrI[0][p] + 0.3 * hpHdrI[1][p]
                    }
                    1 -> {
                        hpSmR[p] = 0.25 * hpHdrR[0][p] + 0.5 * hpHdrR[1][p] + 0.25 * hpHdrR[2][p]
                        hpSmI[p] = 0.25 * hpHdrI[0][p] + 0.5 * hpHdrI[1][p] + 0.25 * hpHdrI[2][p]
                    }
                    else -> {
                        hpSmR[p] = 0.3 * hpHdrR[1][p] + 0.7 * hpHdrR[2][p]
                        hpSmI[p] = 0.3 * hpHdrI[1][p] + 0.7 * hpHdrI[2][p]
                    }
                }
            }
            equalizeFromPilots(yHdrR[rep], yHdrI[rep], hpSmR, hpSmI, penH[rep], eqR, eqI, eqW)
            val shift = (rep * 48) % 144
            for (bi in 0 until 120) {
                val idx = (bi + shift) % 144
                soft[bi] += eqR[idx] * eqW[idx]
            }
        }

        val hdr = ByteArray(15)
        for (bi in 0 until 120) {
            if (soft[bi] > 0.0) hdr[bi ushr 3] = (hdr[bi ushr 3].toInt() or (1 shl (7 - (bi and 7)))).toByte()
        }
        if ((hdr[0].toInt() and 0xFF) != HfDrmProtocol.MAGIC_HF) return Pair(Status.BAD_HEADER, 0)
        val rxHCrc = ((hdr[13].toInt() and 0xFF) shl 8) or (hdr[14].toInt() and 0xFF)
        if (HyperProtocol.crc16Ccitt(hdr, 13) != rxHCrc) return Pair(Status.BAD_HEADER, 0)

        val mode = hdr[1].toInt() and 0xFF
        val pktType = hdr[2].toInt() and 0xFF
        val sid = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
        val seq = ((hdr[5].toInt() and 0xFF) shl 8) or (hdr[6].toInt() and 0xFF)
        val tot = ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
        val plen = ((hdr[9].toInt() and 0xFF) shl 8) or (hdr[10].toInt() and 0xFF)
        val flags = hdr[11].toInt() and 0xFF
        val rsNsym = hdr[12].toInt() and 0xFF
        if (mode !in 0..2 || plen > 4096 || tot == 0) return Pair(Status.BAD_HEADER, 0)

        val origLen = plen + 2
        val nBlks = (origLen + ReedSolomonGF256.HF_RS_MAX_DATA_PER_BLOCK - 1) / ReedSolomonGF256.HF_RS_MAX_DATA_PER_BLOCK
        val totCoded = origLen + nBlks * rsNsym
        val bpb = when (mode) {
            HfDrmProtocol.MODE_BPSK -> 1
            HfDrmProtocol.MODE_QPSK -> 2
            else -> 4
        }
        val bpsym = (144 * bpb) / 8
        val nSyms = (totCoded + bpsym - 1) / bpsym
        val burstEnd = hdrStart + (3 + nSyms) * HfDrmProtocol.HF_SYM
        if (burstEnd > sigLen) return Pair(Status.NEED_MORE, 0)

        val yListR = Array(nSyms) { DoubleArray(0) }
        val yListI = Array(nSyms) { DoubleArray(0) }
        val penList = DoubleArray(nSyms)
        val hpListR = Array(nSyms) { DoubleArray(48) }
        val hpListI = Array(nSyms) { DoubleArray(48) }

        for (s in 0 until nSyms) {
            val (yr, yi, pen) = fftSym(hdrStart + (3 + s) * HfDrmProtocol.HF_SYM + HfDrmProtocol.HF_CP)
            yListR[s] = yr; yListI[s] = yi; penList[s] = pen
            for (p in 0 until 48) {
                val pb = HfDrmProtocol.PILOT_FFT[p]
                val cr = HfDrmProtocol.CE_REF_RE[pb]; val ci = HfDrmProtocol.CE_REF_IM[pb]
                hpListR[s][p] = yr[pb] * cr + yi[pb] * ci
                hpListI[s][p] = yi[pb] * cr - yr[pb] * ci
            }
        }

        val totalBytesOut = nSyms * bpsym
        val rawCoded = ByteArray(totalBytesOut)
        val byteRel = DoubleArray(totalBytesOut) { Double.MAX_VALUE }
        var bitPos = 0
        var evmE = 0.0
        var evmS = 0.0

        fun pushSoftBit(bit: Int, rel: Double) {
            val byteI = bitPos ushr 3
            if (bit != 0) {
                rawCoded[byteI] = (rawCoded[byteI].toInt() or (1 shl (7 - (bitPos and 7)))).toByte()
            }
            if (rel < byteRel[byteI]) byteRel[byteI] = rel
            bitPos++
        }

        for (s in 0 until nSyms) {
            for (p in 0 until 48) {
                when {
                    nSyms == 1 -> { hpSmR[p] = hpListR[0][p]; hpSmI[p] = hpListI[0][p] }
                    s == 0 -> {
                        hpSmR[p] = 0.65 * hpListR[0][p] + 0.35 * hpListR[1][p]
                        hpSmI[p] = 0.65 * hpListI[0][p] + 0.35 * hpListI[1][p]
                    }
                    s == nSyms - 1 -> {
                        hpSmR[p] = 0.35 * hpListR[s - 1][p] + 0.65 * hpListR[s][p]
                        hpSmI[p] = 0.35 * hpListI[s - 1][p] + 0.65 * hpListI[s][p]
                    }
                    else -> {
                        hpSmR[p] = 0.25 * hpListR[s - 1][p] + 0.50 * hpListR[s][p] + 0.25 * hpListR[s + 1][p]
                        hpSmI[p] = 0.25 * hpListI[s - 1][p] + 0.50 * hpListI[s][p] + 0.25 * hpListI[s + 1][p]
                    }
                }
            }
            equalizeFromPilots(yListR[s], yListI[s], hpSmR, hpSmI, penList[s], eqR, eqI, eqW)

            when (mode) {
                HfDrmProtocol.MODE_BPSK -> {
                    for (d in 0 until 144) {
                        val zr = eqR[d]; val zi = eqI[d]; val w = eqW[d]
                        val b0 = if (zr > 0.0) 1 else 0
                        pushSoftBit(b0, w * abs(zr))
                        val ir = if (b0 == 1) 1.0 else -1.0
                        val dr = zr - ir
                        evmE += w * (dr * dr + zi * zi)
                        evmS += w
                    }
                }
                HfDrmProtocol.MODE_QPSK -> {
                    val sc = sqrt(2.0)
                    for (d in 0 until 144) {
                        val zr = eqR[d] * sc; val zi = eqI[d] * sc; val w = eqW[d]
                        val bi = if (zr > 0.0) 1 else 0
                        val bq = if (zi > 0.0) 1 else 0
                        pushSoftBit(bi, w * abs(zr))
                        pushSoftBit(bq, w * abs(zi))
                        val ir = HfDrmProtocol.PAM2[bi]; val ii = HfDrmProtocol.PAM2[bq]
                        val dr = zr - ir; val di = zi - ii
                        evmE += w * (dr * dr + di * di)
                        evmS += w * (ir * ir + ii * ii)
                    }
                }
                else -> {
                    val sc = sqrt(10.0)
                    for (d in 0 until 144) {
                        val zr = eqR[d] * sc; val zi = eqI[d] * sc; val w = eqW[d]
                        val bi = HfDrmProtocol.pam4Demap(zr)
                        val bq = HfDrmProtocol.pam4Demap(zi)
                        val mi = min(abs(zr), abs(abs(zr) - 2.0))
                        val mq = min(abs(zi), abs(abs(zi) - 2.0))
                        pushSoftBit((bi ushr 1) and 1, w * mi); pushSoftBit(bi and 1, w * mi)
                        pushSoftBit((bq ushr 1) and 1, w * mq); pushSoftBit(bq and 1, w * mq)
                        val ir = HfDrmProtocol.PAM4[bi]; val ii = HfDrmProtocol.PAM4[bq]
                        val dr = zr - ir; val di = zi - ii
                        evmE += w * (dr * dr + di * di)
                        evmS += w * (ir * ir + ii * ii)
                    }
                }
            }
        }

        val evmDb = 10.0 * log10((evmS + 1e-12) / (evmE + 1e-12))
        val (dec, fixed, erased) = ReedSolomonGF256.deinterleaveAndDecodeGmd(
            rawCoded, byteRel, origLen, rsNsym, ReedSolomonGF256.HF_RS_MAX_DATA_PER_BLOCK
        )
        if (dec == null) return Pair(Status.FEC_FAIL, burstEnd)

        val rxCrc = ((dec[plen].toInt() and 0xFF) shl 8) or (dec[plen + 1].toInt() and 0xFF)
        if (HyperProtocol.crc16Ccitt(dec, plen) != rxCrc) return Pair(Status.CRC_FAIL, burstEnd)

        val pay = dec.copyOfRange(0, plen)
        listener.onHfPacket(mode, pktType, sid, seq, tot, flags, pay, fixed, erased, evmDb, totCfo)
        return Pair(Status.OK, burstEnd)
    }

    private fun decodeFromCoarse(peakI: Int, frac: Double): Pair<Status, Int> {
        val probeStart = peakI + 128
        if (probeStart + HfDrmProtocol.HF_FFT > bufLen) return Pair(Status.NEED_MORE, 0)

        val sigFracR = DoubleArray(bufLen)
        val sigFracI = DoubleArray(bufLen)
        for (i in 0 until bufLen) {
            val ang = -2.0 * PI * frac * i
            val c = cos(ang); val s = sin(ang)
            val r = bufRe[i]; val im = bufIm[i]
            sigFracR[i] = r * c - im * s
            sigFracI[i] = r * s + im * c
        }

        val (pR, pI, _) = blankQrnAdaptive(sigFracR, sigFracI, probeStart, HfDrmProtocol.HF_FFT, 3.4)
        fft.fftInPlace(pR, pI)

        var bestPar = 0.0
        var bestK = 0
        var bestPi = 0
        var bestHAbs = DoubleArray(HfDrmProtocol.HF_FFT)
        val hcR = DoubleArray(HfDrmProtocol.HF_FFT)
        val hcI = DoubleArray(HfDrmProtocol.HF_FFT)

        for (k in -maxIntCfoBins..maxIntCfoBins) {
            hcR.fill(0.0); hcI.fill(0.0)
            for (b in HfDrmProtocol.ALL_FFT) {
                val sb = ((b + k) % HfDrmProtocol.HF_FFT + HfDrmProtocol.HF_FFT) % HfDrmProtocol.HF_FFT
                val yr = pR[sb]; val yi = pI[sb]
                val cr = HfDrmProtocol.CE_REF_RE[b]; val ci = HfDrmProtocol.CE_REF_IM[b]
                hcR[b] = yr * cr + yi * ci
                hcI[b] = yi * cr - yr * ci
            }
            fft.ifftInPlace(hcR, hcI)
            var pk = 0.0; var pi = 0; var sumA = 0.0
            val curAbs = DoubleArray(HfDrmProtocol.HF_FFT)
            for (i in 0 until HfDrmProtocol.HF_FFT) {
                val a = hypot(hcR[i], hcI[i])
                curAbs[i] = a; sumA += a
                if (a > pk) { pk = a; pi = i }
            }
            val par = pk / (sumA / HfDrmProtocol.HF_FFT.toDouble() + 1e-12)
            if (par > bestPar) {
                bestPar = par; bestK = k; bestPi = pi; bestHAbs = curAbs
            }
        }
        if (bestPar < 3.4) return Pair(Status.BAD_HEADER, peakI + 128)

        // Leading-edge path detection
        var sumMean = 0.0
        for (a in bestHAbs) sumMean += a
        val meanVal = sumMean / HfDrmProtocol.HF_FFT.toDouble()
        val leadThr = max(0.32 * bestHAbs[bestPi], 3.0 * meanVal)
        var leadPi = bestPi
        for (back in 34 downTo 1) {
            val idxB = (bestPi - back + HfDrmProtocol.HF_FFT) % HfDrmProtocol.HF_FFT
            if (bestHAbs[idxB] >= leadThr) {
                leadPi = idxB
                break
            }
        }

        val totCfo = frac + (bestK.toDouble() / HfDrmProtocol.HF_FFT.toDouble())
        val sigDR: DoubleArray
        val sigDI: DoubleArray
        if (bestK != 0) {
            sigDR = DoubleArray(bufLen)
            sigDI = DoubleArray(bufLen)
            for (i in 0 until bufLen) {
                val ang = -2.0 * PI * totCfo * i
                val c = cos(ang); val s = sin(ang)
                val r = bufRe[i]; val im = bufIm[i]
                sigDR[i] = r * c - im * s
                sigDI[i] = r * s + im * c
            }
        } else {
            sigDR = sigFracR
            sigDI = sigFracI
        }

        var cand = probeStart + leadPi
        while (cand - HfDrmProtocol.HF_FFT >= peakI - 64) cand -= HfDrmProtocol.HF_FFT
        while (cand < peakI - 64) cand += HfDrmProtocol.HF_FFT

        val shifts = intArrayOf(0, HfDrmProtocol.HF_FFT, -HfDrmProtocol.HF_FFT, 2 * HfDrmProtocol.HF_FFT)
        for (sh in shifts) {
            val (st, ep) = tryDecode(sigDR, sigDI, bufLen, cand + sh - timingShift, totCfo)
            when (st) {
                Status.NEED_MORE -> return Pair(Status.NEED_MORE, 0)
                Status.OK, Status.FEC_FAIL, Status.CRC_FAIL -> return Pair(st, ep)
                Status.BAD_HEADER -> {}
            }
        }
        return Pair(Status.BAD_HEADER, peakI + 256)
    }

    fun feed(re: FloatArray, im: FloatArray, count: Int = re.size) {
        if (count <= 0) return
        if (bufLen + count > bufRe.size) {
            val newSize = max(bufRe.size * 2, bufLen + count)
            bufRe = bufRe.copyOf(newSize)
            bufIm = bufIm.copyOf(newSize)
        }
        for (i in 0 until count) {
            bufRe[bufLen] = re[i].toDouble()
            bufIm[bufLen] = im[i].toDouble()
            bufLen++
        }

        while (true) {
            if (state == State.SEARCH) {
                val minN = 2 * HfDrmProtocol.HF_FFT + 320
                if (bufLen < minN) break
                val (cR, cI, _) = blankQrnAdaptive(bufRe, bufIm, 0, bufLen, 3.6)
                val limit = bufLen - 2 * HfDrmProtocol.HF_FFT - 256
                var found = -1
                var bestCfo = 0.0
                var i = 0
                while (i < limit) {
                    var pR = 0.0; var pI = 0.0; var rPow = 0.0
                    for (k in 0 until HfDrmProtocol.HF_FFT) {
                        val ar = cR[i + k]; val ai = cI[i + k]
                        val br = cR[i + HfDrmProtocol.HF_FFT + k]; val bi = cI[i + HfDrmProtocol.HF_FFT + k]
                        // conj(a) * b
                        pR += ar * br + ai * bi
                        pI += ar * bi - ai * br
                        rPow += br * br + bi * bi
                    }
                    if (rPow > 1e-6) {
                        val m = hypot(pR, pI) / (rPow + 1e-12)
                        if (m > 0.42) {
                            var pkI = i; var bm = m; var bpR = pR; var bpI = pI
                            val refEnd = min(i + 240, bufLen - 2 * HfDrmProtocol.HF_FFT)
                            var j = i + 16
                            while (j < refEnd) {
                                var pjR = 0.0; var pjI = 0.0; var rj = 0.0
                                for (k in 0 until HfDrmProtocol.HF_FFT) {
                                    val ar = cR[j + k]; val ai = cI[j + k]
                                    val br = cR[j + HfDrmProtocol.HF_FFT + k]; val bi = cI[j + HfDrmProtocol.HF_FFT + k]
                                    pjR += ar * br + ai * bi
                                    pjI += ar * bi - ai * br
                                    rj += br * br + bi * bi
                                }
                                val mj = hypot(pjR, pjI) / (rj + 1e-12)
                                if (mj > bm) { bm = mj; pkI = j; bpR = pjR; bpI = pjI }
                                j += 16
                            }
                            found = pkI
                            bestCfo = atan2(bpI, bpR) / (2.0 * PI * HfDrmProtocol.HF_FFT.toDouble())
                            break
                        }
                    }
                    i += 16
                }
                if (found >= 0) {
                    state = State.DECODE
                    coarsePos = found
                    fracCfo = bestCfo
                } else {
                    compact(limit)
                    break
                }
            } else {
                val (st, cons) = decodeFromCoarse(coarsePos, fracCfo)
                if (st == Status.NEED_MORE) {
                    if (bufLen > 12000 * 6) {
                        compact(coarsePos + 256)
                        state = State.SEARCH
                    }
                    break
                }
                compact(max(1, cons))
                state = State.SEARCH
            }
        }
    }
}
