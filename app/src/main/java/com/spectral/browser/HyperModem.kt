package com.spectral.browser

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

object HyperProtocol {
    const val SAMPLE_RATE = 44100
    const val FFT_SIZE = 1024
    const val CP_SIZE = 128
    const val SYM_SIZE = FFT_SIZE + CP_SIZE // 1152
    const val SC_HALF = 512

    const val START_BIN = 12  // 516.8 Hz
    const val END_BIN = 412   // 17,743.4 Hz
    const val NUM_ALL_BINS = END_BIN - START_BIN + 1 // 401

    const val MAGIC_HYPER = 0x48
    const val MODE_QPSK = 0
    const val MODE_16QAM = 1
    const val MODE_64QAM = 2

    const val PKT_INDEX = 0x01
    const val PKT_FILE_CHUNK = 0x02
    const val PKT_DELTA_STREAM = 0x03
    const val PKT_LIVE_SNAPSHOT = 0x04

    const val FLAG_ZLIB = 0x01
    const val MEDIA_TEXT = 0
    const val MEDIA_HTML = 1
    const val MEDIA_IMAGE = 2
    const val MEDIA_BINARY = 3
    const val MEDIA_INDEX = 4
    const val MEDIA_LIVE_DASH = 5

    val PILOT_BINS: IntArray
    val DATA_BINS: IntArray
    val CE_REF_RE = DoubleArray(FFT_SIZE / 2 + 1)
    val CE_REF_IM = DoubleArray(FFT_SIZE / 2 + 1)

    val PAM2_MAP = doubleArrayOf(-1.0, 1.0)
    val PAM4_MAP = doubleArrayOf(-3.0, -1.0, 3.0, 1.0)
    val PAM8_MAP = doubleArrayOf(-7.0, -5.0, -1.0, -3.0, 7.0, 5.0, 1.0, 3.0)

    init {
        val pilots = ArrayList<Int>(41)
        val datas = ArrayList<Int>(360)
        for (b in START_BIN..END_BIN) {
            if ((b - START_BIN) % 10 == 0) pilots.add(b) else datas.add(b)
        }
        PILOT_BINS = pilots.toIntArray()
        DATA_BINS = datas.toIntArray()

        // Exact unsigned 32-bit LCG matching server_hyper.py _lcg_seq(0x87654321, 513)
        var x = 0x87654321L
        val ceR = LongArray(FFT_SIZE / 2 + 1)
        for (i in ceR.indices) {
            x = (1664525L * x + 1013904223L) and 0xFFFFFFFFL
            ceR[i] = x
        }
        for (idx in 0 until NUM_ALL_BINS) {
            val b = START_BIN + idx
            val flip = if ((ceR[b] and 1L) != 0L) PI else 0.0
            val phi = PI * (idx.toDouble() * idx.toDouble()) / NUM_ALL_BINS.toDouble() + flip
            CE_REF_RE[b] = cos(phi)
            CE_REF_IM[b] = sin(phi)
        }
    }

    fun modeName(mode: Int): String = when (mode) {
        MODE_QPSK -> "QPSK (27.6k)"
        MODE_16QAM -> "16-QAM (55.1k)"
        MODE_64QAM -> "64-QAM (82.7k)"
        else -> "Unknown"
    }

    fun pktTypeName(pktType: Int): String = when (pktType) {
        PKT_INDEX -> "فهرس"
        PKT_FILE_CHUNK -> "ملف"
        PKT_DELTA_STREAM -> "Delta-DOM"
        PKT_LIVE_SNAPSHOT -> "لوحة حية"
        else -> "حزمة"
    }

    fun pam4Demap(v: Double): Int = when {
        v < -2.0 -> 0
        v < 0.0 -> 1
        v < 2.0 -> 3
        else -> 2
    }

    fun pam8Demap(v: Double): Int = when {
        v < -6.0 -> 0
        v < -4.0 -> 1
        v < -2.0 -> 3
        v < 0.0 -> 2
        v < 2.0 -> 6
        v < 4.0 -> 7
        v < 6.0 -> 5
        else -> 4
    }

    fun crc16Ccitt(data: ByteArray, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            for (b in 0 until 8) {
                crc = if ((crc and 0x8000) != 0) {
                    ((crc shl 1) xor 0x1021) and 0xFFFF
                } else {
                    (crc shl 1) and 0xFFFF
                }
            }
        }
        return crc
    }
}

interface HyperDemodListener {
    fun onWidebandSpectrum(bars32: FloatArray, avgDb: Int, isLocked: Boolean, statusText: String)
    fun onHyperPacket(
        mode: Int,
        pktType: Int,
        streamId: Int,
        seqIdx: Int,
        totalChunks: Int,
        flags: Int,
        payload: ByteArray,
        rsFixedBytes: Int,
        evmDb: Double,
        burstMs: Int
    )
    fun onHyperError(reason: String, mode: Int, evmDb: Double)
}

class HyperLiveDemodulator(
    private val listener: HyperDemodListener
) {
    private val fft = ComplexFft1024()
    private val halfBins = HyperProtocol.FFT_SIZE / 2 + 1

    private var buf = DoubleArray(32768)
    private var bufLen = 0

    private enum class State { SEARCH, DECODE }
    private var state = State.SEARCH
    private var coarsePos = 0

    private val tmpRe = DoubleArray(HyperProtocol.FFT_SIZE)
    private val tmpIm = DoubleArray(HyperProtocol.FFT_SIZE)
    private val tmpRe2 = DoubleArray(HyperProtocol.FFT_SIZE)
    private val tmpIm2 = DoubleArray(HyperProtocol.FFT_SIZE)
    private val hRe = DoubleArray(halfBins)
    private val hIm = DoubleArray(halfBins)
    private val hCircRe = DoubleArray(halfBins)
    private val hCircIm = DoubleArray(halfBins)
    private val impWorkRe = DoubleArray(HyperProtocol.FFT_SIZE)
    private val impWorkIm = DoubleArray(HyperProtocol.FFT_SIZE)
    private val impReal = DoubleArray(HyperProtocol.FFT_SIZE)
    private val clipWin = DoubleArray(HyperProtocol.FFT_SIZE)
    private val eqRe = DoubleArray(HyperProtocol.DATA_BINS.size)
    private val eqIm = DoubleArray(HyperProtocol.DATA_BINS.size)
    private val pErrs = DoubleArray(HyperProtocol.PILOT_BINS.size)
    private val pBins = DoubleArray(HyperProtocol.PILOT_BINS.size)
    private val pWeights = DoubleArray(HyperProtocol.PILOT_BINS.size)
    private val specBars = FloatArray(32)

    private var uiCounter = 0

    private fun compactBuf(consume: Int) {
        val c = min(bufLen, max(0, consume))
        if (c <= 0) return
        val rem = bufLen - c
        if (rem > 0) {
            buf.copyInto(buf, 0, c, bufLen)
        }
        bufLen = rem
    }

    private fun updateSpectrumTelemetry() {
        if (bufLen < HyperProtocol.FFT_SIZE) return
        val off = bufLen - HyperProtocol.FFT_SIZE
        fft.compute(buf, off, tmpRe, tmpIm)
        var energySum = 0.0
        val startB = HyperProtocol.START_BIN
        val totalB = HyperProtocol.NUM_ALL_BINS
        val perBar = totalB / 32

        for (bar in 0 until 32) {
            val b0 = startB + bar * perBar
            val b1 = if (bar == 31) HyperProtocol.END_BIN else (b0 + perBar - 1)
            var sumMag = 0.0
            var cnt = 0
            for (b in b0..b1) {
                val m = hypot(tmpRe[b], tmpIm[b])
                sumMag += m
                energySum += m
                cnt++
            }
            val avgM = sumMag / max(1, cnt)
            val norm = ((20.0 * log10(max(avgM / 512.0, 1e-5)) + 74.0) / 56.0).toFloat()
            specBars[bar] = max(0.03f, min(1.0f, norm))
        }
        val avgAmp = energySum / totalB.toDouble()
        val db = (20.0 * log10(max(avgAmp / 512.0, 1e-6))).toInt()
        val stage = if (state == State.SEARCH) {
            "استعداد صامت Hyper v2.0 (0.5-17.7 kHz | 360 حاملة)..."
        } else {
            "⚡ استقبال Hyper-Live فائق السرعة..."
        }
        listener.onWidebandSpectrum(specBars.copyOf(), db, state != State.SEARCH, stage)
    }

    private fun equalizeSymbol(cpStart: Int, impClip: Double) {
        val fftStart = cpStart + HyperProtocol.CP_SIZE
        for (i in 0 until HyperProtocol.FFT_SIZE) {
            val v = buf[fftStart + i]
            clipWin[i] = when {
                v > impClip -> impClip
                v < -impClip -> -impClip
                else -> v
            }
        }
        fft.compute(clipWin, 0, tmpRe, tmpIm)

        var pCnt = 0
        var gainNum = 0.0
        var gainDen = 0.0
        for (pb in HyperProtocol.PILOT_BINS) {
            val hr = hRe[pb]
            val hi = hIm[pb]
            val hm2 = hr * hr + hi * hi
            if (hm2 < 1e-12) continue
            val yr = tmpRe[pb]
            val yi = tmpIm[pb]
            val zr = (yr * hr + yi * hi) / hm2
            val zi = (yi * hr - yr * hi) / hm2
            pErrs[pCnt] = atan2(zi, zr)
            pBins[pCnt] = pb.toDouble()
            pWeights[pCnt] = hm2
            pCnt++
            gainNum += hypot(zr, zi) * hm2
            gainDen += hm2
        }

        for (i in 1 until pCnt) {
            var diff = pErrs[i] - pErrs[i - 1]
            while (diff > PI) diff -= 2.0 * PI
            while (diff < -PI) diff += 2.0 * PI
            pErrs[i] = pErrs[i - 1] + diff
        }

        var sw = 0.0
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until pCnt) {
            val w = pWeights[i]
            val x = pBins[i]
            val y = pErrs[i]
            sw += w
            sx += w * x
            sy += w * y
            sxx += w * x * x
            sxy += w * x * y
        }
        val denom = sw * sxx - sx * sx
        val slope = if (abs(denom) > 1e-12) (sw * sxy - sx * sy) / denom else 0.0
        val intercept = if (sw > 1e-12) (sy - slope * sx) / sw else 0.0
        val gain = if (gainDen > 1e-12) gainNum / gainDen else 1.0

        val dataBins = HyperProtocol.DATA_BINS
        for (idx in dataBins.indices) {
            val b = dataBins[idx]
            val ang = slope * b + intercept
            val cr = gain * cos(ang)
            val ci = gain * sin(ang)
            val hr = hRe[b]
            val hi = hIm[b]
            val er = hr * cr - hi * ci
            val ei = hr * ci + hi * cr
            val den = er * er + ei * ei + 1e-12
            val yr = tmpRe[b]
            val yi = tmpIm[b]
            eqRe[idx] = (yr * er + yi * ei) / den
            eqIm[idx] = (yi * er - yr * ei) / den
        }
    }

    private enum class DecodeStatus { NEED_MORE, OK, BAD_HEADER, FEC_FAIL, CRC_FAIL }

    private fun tryDecodeAtCe1(ce1Start: Int): Pair<DecodeStatus, Int> {
        if (ce1Start < 0) return Pair(DecodeStatus.BAD_HEADER, 0)
        val ce2Start = ce1Start + HyperProtocol.FFT_SIZE
        val hdrSymStart = ce2Start + HyperProtocol.FFT_SIZE
        if (hdrSymStart + HyperProtocol.SYM_SIZE > bufLen) {
            return Pair(DecodeStatus.NEED_MORE, 0)
        }

        fft.compute(buf, ce1Start, tmpRe, tmpIm)
        fft.compute(buf, ce2Start, tmpRe2, tmpIm2)
        for (b in 0 until halfBins) {
            hRe[b] = 0.5 * (tmpRe[b] + tmpRe2[b])
            hIm[b] = 0.5 * (tmpIm[b] + tmpIm2[b])
        }

        var sqSum = 0.0
        val ceTotal = 2 * HyperProtocol.FFT_SIZE
        for (i in 0 until ceTotal) {
            val v = buf[ce1Start + i]
            sqSum += v * v
        }
        val impClip = 4.2 * (sqrt(sqSum / ceTotal.toDouble()) + 1e-9)

        equalizeSymbol(hdrSymStart, impClip)
        val soft = DoubleArray(120)
        val dataBins = HyperProtocol.DATA_BINS
        for (rep in 0 until 3) {
            for (bi in 0 until 120) {
                val dIdx = rep * 120 + bi
                val b = dataBins[dIdx]
                val w = hRe[b] * hRe[b] + hIm[b] * hIm[b]
                soft[bi] += eqRe[dIdx] * w
            }
        }
        val hdr = ByteArray(15)
        for (bi in 0 until 120) {
            if (soft[bi] > 0.0) {
                hdr[bi ushr 3] = (hdr[bi ushr 3].toInt() or (1 shl (7 - (bi and 7)))).toByte()
            }
        }
        if ((hdr[0].toInt() and 0xFF) != HyperProtocol.MAGIC_HYPER) {
            return Pair(DecodeStatus.BAD_HEADER, 0)
        }
        val rxHdrCrc = ((hdr[13].toInt() and 0xFF) shl 8) or (hdr[14].toInt() and 0xFF)
        if (HyperProtocol.crc16Ccitt(hdr, 13) != rxHdrCrc) {
            return Pair(DecodeStatus.BAD_HEADER, 0)
        }

        val mode = hdr[1].toInt() and 0xFF
        val pktType = hdr[2].toInt() and 0xFF
        val streamId = ((hdr[3].toInt() and 0xFF) shl 8) or (hdr[4].toInt() and 0xFF)
        val seqIdx = ((hdr[5].toInt() and 0xFF) shl 8) or (hdr[6].toInt() and 0xFF)
        val totalChunks = ((hdr[7].toInt() and 0xFF) shl 8) or (hdr[8].toInt() and 0xFF)
        val payloadLen = ((hdr[9].toInt() and 0xFF) shl 8) or (hdr[10].toInt() and 0xFF)
        val flags = hdr[11].toInt() and 0xFF
        val rsNsym = hdr[12].toInt() and 0xFF

        if (mode !in 0..2 || payloadLen > 4096 || totalChunks == 0) {
            return Pair(DecodeStatus.BAD_HEADER, 0)
        }

        val origLen = payloadLen + 2
        val totalCoded = if (rsNsym > 0) {
            val nBlks = (origLen + ReedSolomonGF256.RS_MAX_DATA_PER_BLOCK - 1) / ReedSolomonGF256.RS_MAX_DATA_PER_BLOCK
            origLen + nBlks * rsNsym
        } else {
            origLen
        }

        val bitsPerBin = when (mode) {
            HyperProtocol.MODE_QPSK -> 2
            HyperProtocol.MODE_16QAM -> 4
            else -> 6
        }
        val bytesPerSym = (dataBins.size * bitsPerBin) / 8
        val numDataSyms = (totalCoded + bytesPerSym - 1) / bytesPerSym
        val burstEnd = hdrSymStart + (1 + numDataSyms) * HyperProtocol.SYM_SIZE
        if (burstEnd > bufLen) {
            return Pair(DecodeStatus.NEED_MORE, 0)
        }

        val rawCoded = ByteArray(numDataSyms * bytesPerSym)
        var bitPos = 0
        var evmErrSq = 0.0
        var evmSigSq = 0.0

        fun pushBit(bit: Int) {
            if (bit != 0) {
                val byteI = bitPos ushr 3
                val shift = 7 - (bitPos and 7)
                rawCoded[byteI] = (rawCoded[byteI].toInt() or (1 shl shift)).toByte()
            }
            bitPos++
        }

        for (s in 0 until numDataSyms) {
            equalizeSymbol(hdrSymStart + (1 + s) * HyperProtocol.SYM_SIZE, impClip)
            when (mode) {
                HyperProtocol.MODE_QPSK -> {
                    val sc = sqrt(2.0)
                    for (i in dataBins.indices) {
                        val zr = eqRe[i] * sc
                        val zi = eqIm[i] * sc
                        val bi = if (zr > 0.0) 1 else 0
                        val bq = if (zi > 0.0) 1 else 0
                        pushBit(bi)
                        pushBit(bq)
                        val ir = HyperProtocol.PAM2_MAP[bi]
                        val ii = HyperProtocol.PAM2_MAP[bq]
                        val dr = zr - ir; val di = zi - ii
                        evmErrSq += dr * dr + di * di
                        evmSigSq += ir * ir + ii * ii
                    }
                }
                HyperProtocol.MODE_16QAM -> {
                    val sc = sqrt(10.0)
                    for (i in dataBins.indices) {
                        val zr = eqRe[i] * sc
                        val zi = eqIm[i] * sc
                        val bi = HyperProtocol.pam4Demap(zr)
                        val bq = HyperProtocol.pam4Demap(zi)
                        pushBit((bi ushr 1) and 1); pushBit(bi and 1)
                        pushBit((bq ushr 1) and 1); pushBit(bq and 1)
                        val ir = HyperProtocol.PAM4_MAP[bi]
                        val ii = HyperProtocol.PAM4_MAP[bq]
                        val dr = zr - ir; val di = zi - ii
                        evmErrSq += dr * dr + di * di
                        evmSigSq += ir * ir + ii * ii
                    }
                }
                else -> {
                    val sc = sqrt(42.0)
                    for (i in dataBins.indices) {
                        val zr = eqRe[i] * sc
                        val zi = eqIm[i] * sc
                        val bi = HyperProtocol.pam8Demap(zr)
                        val bq = HyperProtocol.pam8Demap(zi)
                        pushBit((bi ushr 2) and 1); pushBit((bi ushr 1) and 1); pushBit(bi and 1)
                        pushBit((bq ushr 2) and 1); pushBit((bq ushr 1) and 1); pushBit(bq and 1)
                        val ir = HyperProtocol.PAM8_MAP[bi]
                        val ii = HyperProtocol.PAM8_MAP[bq]
                        val dr = zr - ir; val di = zi - ii
                        evmErrSq += dr * dr + di * di
                        evmSigSq += ir * ir + ii * ii
                    }
                }
            }
        }

        val evmDb = 10.0 * log10((evmSigSq + 1e-12) / (evmErrSq + 1e-12))
        val (decoded, fixedBytes) = ReedSolomonGF256.deinterleaveAndDecode(rawCoded, origLen, rsNsym)
        if (decoded == null) {
            listener.onHyperError("فشل تصحيح RS-FEC (تشويش أعلى من طاقة الوضع)", mode, evmDb)
            return Pair(DecodeStatus.FEC_FAIL, burstEnd)
        }

        val rxCrc = ((decoded[payloadLen].toInt() and 0xFF) shl 8) or (decoded[payloadLen + 1].toInt() and 0xFF)
        if (HyperProtocol.crc16Ccitt(decoded, payloadLen) != rxCrc) {
            listener.onHyperError("خطأ CRC-16 بعد فك التشفير", mode, evmDb)
            return Pair(DecodeStatus.CRC_FAIL, burstEnd)
        }

        val payload = decoded.copyOfRange(0, payloadLen)
        val totalBurstSamples = 1280 + 2304 + (1 + numDataSyms) * HyperProtocol.SYM_SIZE
        val burstMs = (totalBurstSamples * 1000) / HyperProtocol.SAMPLE_RATE
        listener.onHyperPacket(mode, pktType, streamId, seqIdx, totalChunks, flags, payload, fixedBytes, evmDb, burstMs)
        return Pair(DecodeStatus.OK, burstEnd)
    }

    private fun decodeFromCoarse(scPeakIdx: Int): Pair<DecodeStatus, Int> {
        val probeStart = scPeakIdx + 400
        if (probeStart + HyperProtocol.FFT_SIZE > bufLen) {
            return Pair(DecodeStatus.NEED_MORE, 0)
        }

        fft.compute(buf, probeStart, tmpRe, tmpIm)
        for (b in 0 until halfBins) {
            hCircRe[b] = 0.0
            hCircIm[b] = 0.0
        }
        for (b in HyperProtocol.START_BIN..HyperProtocol.END_BIN) {
            val yr = tmpRe[b]
            val yi = tmpIm[b]
            val xr = HyperProtocol.CE_REF_RE[b]
            val xi = HyperProtocol.CE_REF_IM[b]
            hCircRe[b] = yr * xr + yi * xi
            hCircIm[b] = yi * xr - yr * xi
        }
        fft.inverseRealHalf(hCircRe, hCircIm, impWorkRe, impWorkIm, impReal)

        var peakIdx = 0
        var peakVal = 0.0
        var sumAbs = 0.0
        for (i in 0 until HyperProtocol.FFT_SIZE) {
            val a = abs(impReal[i])
            sumAbs += a
            if (a > peakVal) {
                peakVal = a
                peakIdx = i
            }
        }
        val meanAbs = sumAbs / HyperProtocol.FFT_SIZE.toDouble()
        val par = peakVal / (meanAbs + 1e-12)
        if (par < 5.0) {
            return Pair(DecodeStatus.BAD_HEADER, scPeakIdx + 256)
        }

        var cand = probeStart + peakIdx
        while (cand - HyperProtocol.FFT_SIZE >= scPeakIdx + 80) cand -= HyperProtocol.FFT_SIZE
        while (cand < scPeakIdx + 80) cand += HyperProtocol.FFT_SIZE

        val shifts = intArrayOf(0, -HyperProtocol.FFT_SIZE, HyperProtocol.FFT_SIZE)
        for (sh in shifts) {
            val (st, endPos) = tryDecodeAtCe1(cand + sh - 12)
            when (st) {
                DecodeStatus.NEED_MORE -> return Pair(DecodeStatus.NEED_MORE, 0)
                DecodeStatus.OK, DecodeStatus.FEC_FAIL, DecodeStatus.CRC_FAIL -> return Pair(st, endPos)
                DecodeStatus.BAD_HEADER -> {}
            }
        }
        return Pair(DecodeStatus.BAD_HEADER, scPeakIdx + 512)
    }

    fun feed(pcm: ShortArray, count: Int) {
        if (count <= 0) return
        if (bufLen + count > buf.size) {
            buf = buf.copyOf(max(buf.size * 2, bufLen + count))
        }
        for (i in 0 until count) {
            buf[bufLen++] = pcm[i] / 32768.0
        }

        uiCounter++
        if (uiCounter >= 4) {
            uiCounter = 0
            updateSpectrumTelemetry()
        }

        while (true) {
            if (state == State.SEARCH) {
                val minNeeded = 2 * HyperProtocol.SC_HALF + 640
                if (bufLen < minNeeded) break
                val limit = bufLen - 2 * HyperProtocol.SC_HALF - 352
                var found = -1
                var i = 0
                while (i < limit) {
                    var p = 0.0
                    var r = 0.0
                    for (k in 0 until HyperProtocol.SC_HALF) {
                        val a = buf[i + k]
                        val b = buf[i + HyperProtocol.SC_HALF + k]
                        p += a * b
                        r += b * b
                    }
                    if (r > 0.00025 && p > 0.0) {
                        val m = p / (r + 1e-9)
                        if (m > 0.65) {
                            var peakI = i
                            var bestM = m
                            val refEnd = min(i + 320, bufLen - 2 * HyperProtocol.SC_HALF)
                            var j = i + 32
                            while (j < refEnd) {
                                var pj = 0.0
                                var rj = 0.0
                                for (k in 0 until HyperProtocol.SC_HALF) {
                                    val aj = buf[j + k]
                                    val bj = buf[j + HyperProtocol.SC_HALF + k]
                                    pj += aj * bj
                                    rj += bj * bj
                                }
                                val mj = pj / (rj + 1e-9)
                                if (mj > bestM) {
                                    bestM = mj
                                    peakI = j
                                }
                                j += 32
                            }
                            found = peakI + 2 * HyperProtocol.SC_HALF
                            break
                        }
                    }
                    i += 32
                }
                if (found >= 0) {
                    state = State.DECODE
                    coarsePos = found
                    updateSpectrumTelemetry()
                } else {
                    compactBuf(limit)
                    break
                }
            } else {
                val (st, consume) = decodeFromCoarse(coarsePos)
                if (st == DecodeStatus.NEED_MORE) {
                    if (bufLen > 44100 * 6) {
                        compactBuf(coarsePos + 512)
                        state = State.SEARCH
                    }
                    break
                }
                compactBuf(max(1, consume))
                state = State.SEARCH
            }
        }
    }
}
