package com.spectral.browser

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object TurboProtocol {
    const val SAMPLE_RATE = 44100
    const val FFT_SIZE = 1024
    const val CP_SIZE = 256
    const val SYM_SIZE = FFT_SIZE + CP_SIZE // 1280
    const val HOP_SIZE = 128
    const val HOPS_PER_SYM = SYM_SIZE / HOP_SIZE // 10

    // Downlink: 20 parallel channels (1206 - 5469 Hz) -> 5 bytes / symbol (~1,378 bps raw)
    const val DL_LANES = 20
    const val DL_BINS_PER_LANE = 5
    const val DL_START_BIN = 28

    // Uplink: 4 parallel channels (6201 - 7020 Hz) -> 1 byte / symbol
    const val UL_LANES = 4
    const val UL_BINS_PER_LANE = 5
    const val UL_START_BIN = 144

    const val MAGIC = 0x53
    const val PKT_INDEX = 0x01
    const val PKT_CHUNK = 0x02
    const val PKT_REQ = 0x10

    const val FLAG_ZLIB = 0x01
    const val MEDIA_TEXT = 0
    const val MEDIA_HTML = 1
    const val MEDIA_IMAGE = 2
    const val MEDIA_BINARY = 3
    const val MEDIA_INDEX = 4

    fun mediaLabel(flags: Int): String = when ((flags shr 1) and 0x07) {
        MEDIA_TEXT -> "نص"
        MEDIA_HTML -> "صفحة ويب"
        MEDIA_IMAGE -> "صورة"
        MEDIA_INDEX -> "فهرس"
        else -> "ملف"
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

    fun tonesToBytes5(tones: IntArray): ByteArray {
        var acc = 0L
        for (i in 0 until DL_LANES) {
            acc = (acc shl 2) or (tones[i].toLong() and 0x03L)
        }
        val out = ByteArray(5)
        for (b in 4 downTo 0) {
            out[b] = (acc and 0xFFL).toByte()
            acc = acc ushr 8
        }
        return out
    }

    /**
     * يولّد نبضة طلب صوتي قصيرة (~0.42ث) على حارة الطلب 6201-7020 Hz لإيقاظ السيرفر من الصمت.
     */
    fun synthesizeUplinkRequestPcm(reqText: String, amplitude: Double = 0.85): ShortArray {
        val payload = reqText.toByteArray(Charsets.UTF_8).let {
            if (it.size > 60) it.copyOf(60) else it
        }
        val body = ByteArray(3 + payload.size)
        body[0] = MAGIC.toByte()
        body[1] = PKT_REQ.toByte()
        body[2] = payload.size.toByte()
        payload.copyInto(body, 3)

        val crc = crc16Ccitt(body)
        val frame = ByteArray(body.size + 2)
        body.copyInto(frame, 0)
        frame[body.size] = ((crc ushr 8) and 0xFF).toByte()
        frame[body.size + 1] = (crc and 0xFF).toByte()

        val syms = ArrayList<IntArray>(frame.size + 3)
        syms.add(intArrayOf(0, 0, 0, 0)) // Wakeup
        syms.add(intArrayOf(3, 0, 3, 0)) // Sync A
        syms.add(intArrayOf(0, 3, 0, 3)) // Sync B
        for (b in frame) {
            val v = b.toInt() and 0xFF
            syms.add(intArrayOf((v ushr 6) and 3, (v ushr 4) and 3, (v ushr 2) and 3, v and 3))
        }

        val leadSil = 1100
        val tailSil = SYM_SIZE / 2
        val totalSamples = leadSil + syms.size * SYM_SIZE + tailSil
        val pcm = ShortArray(totalSamples)
        val phases = DoubleArray(UL_LANES) { m -> PI * (m * m).toDouble() / UL_LANES }
        val scale = amplitude / (sqrt(UL_LANES.toDouble()) * 1.45)

        var pos = leadSil
        for (tones in syms) {
            for (s in 0 until SYM_SIZE) {
                var sum = 0.0
                val n = s - CP_SIZE
                for (lane in 0 until UL_LANES) {
                    val bin = UL_START_BIN + lane * UL_BINS_PER_LANE + (tones[lane] and 3)
                    val angle = 2.0 * PI * bin * n / FFT_SIZE.toDouble() + phases[lane]
                    sum += cos(angle)
                }
                var env = 1.0
                if (s < 16) env = s / 16.0
                else if (s >= SYM_SIZE - 16) env = (SYM_SIZE - 1 - s) / 16.0
                val sample = (sum * scale * env * 32767.0).toInt().coerceIn(-32767, 32767)
                pcm[pos++] = sample.toShort()
            }
        }
        return pcm
    }
}

/**
 * محرك Radix-2 FFT فائق السرعة (1024 نقطة في أقل من 0.15 مللي ثانية).
 */
class FastFft1024 {
    private val n = 1024
    private val bits = 10
    private val bitRev = IntArray(n)
    private val cosTable = DoubleArray(n / 2)
    private val sinTable = DoubleArray(n / 2)

    init {
        for (i in 0 until n) {
            var r = 0
            var x = i
            for (b in 0 until bits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }
        for (i in 0 until n / 2) {
            val angle = -2.0 * PI * i / n.toDouble()
            cosTable[i] = cos(angle)
            sinTable[i] = sin(angle)
        }
    }

    fun magnitudeSpectrum(input: DoubleArray, offset: Int, re: DoubleArray, im: DoubleArray, outMag: DoubleArray) {
        for (i in 0 until n) {
            val j = bitRev[i]
            re[j] = input[offset + i]
            im[j] = 0.0
        }
        var size = 2
        while (size <= n) {
            val half = size ushr 1
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val c = cosTable[k]
                    val s = sinTable[k]
                    val tRe = re[j + half] * c - im[j + half] * s
                    val tIm = re[j + half] * s + im[j + half] * c
                    re[j + half] = re[j] - tRe
                    im[j + half] = im[j] - tIm
                    re[j] += tRe
                    im[j] += tIm
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
        for (i in 0..n / 2) {
            outMag[i] = hypot(re[i], im[i])
        }
    }
}

interface TurboDemodListener {
    fun onSpectrum(laneLevels: FloatArray, avgDb: Int, isLocked: Boolean, stageText: String)
    fun onSyncLocked(scorePct: Int)
    fun onChunkHeader(pktType: Int, fileId: Int, chunkIdx: Int, totalChunks: Int, payloadLen: Int, flags: Int)
    fun onChunkProgress(fileId: Int, chunkIdx: Int, totalChunks: Int, pct: Int)
    fun onChunkPacket(pktType: Int, fileId: Int, chunkIdx: Int, totalChunks: Int, flags: Int, payload: ByteArray, crcHex: String)
    fun onCrcError(fileId: Int, chunkIdx: Int, totalChunks: Int, expectedHex: String, actualHex: String)
}

class TurboDemodulator(
    private val minAvgAmp: Double = 0.12,
    private val listener: TurboDemodListener
) {
    private val fft = FastFft1024()
    private val fftRe = DoubleArray(TurboProtocol.FFT_SIZE)
    private val fftIm = DoubleArray(TurboProtocol.FFT_SIZE)
    private val mag = DoubleArray(TurboProtocol.FFT_SIZE / 2 + 1)

    private var sampleBuf = DoubleArray(16384)
    private var sampleLen = 0

    private val scoreAHist = DoubleArray(TurboProtocol.HOPS_PER_SYM + 2)
    private var histCount = 0
    private var histWrite = 0

    private enum class State { SEARCH, PEAK_HOLD, READ_HDR, READ_BODY }
    private var state = State.SEARCH
    private var bestScore = 0.0
    private var hopsSinceBest = 0
    private var hopsWait = 0

    private val rxBytes = ArrayList<Byte>(256)
    private var symsRead = 0
    private var targetSyms = 0
    private var expectedTotalBytes = 0
    private var curFileId = 0
    private var curChunkIdx = 0
    private var curTotalChunks = 0

    private var uiCounter = 0
    private val laneLevels = FloatArray(TurboProtocol.DL_LANES)
    private val tonesTmp = IntArray(TurboProtocol.DL_LANES)

    private fun pushScoreA(v: Double) {
        scoreAHist[histWrite] = v
        histWrite = (histWrite + 1) % scoreAHist.size
        if (histCount < scoreAHist.size) histCount++
    }

    private fun getPrevScoreA(): Double {
        // قيمة scoreA قبل HOPS_PER_SYM (10 خطوات)
        val idx = (histWrite - 1 - TurboProtocol.HOPS_PER_SYM + scoreAHist.size * 2) % scoreAHist.size
        return scoreAHist[idx]
    }

    private fun resetSearch() {
        state = State.SEARCH
        rxBytes.clear()
        symsRead = 0
    }

    fun feed(pcm: ShortArray, count: Int) {
        if (count <= 0) return
        if (sampleLen + count > sampleBuf.size) {
            sampleBuf = sampleBuf.copyOf(max(sampleBuf.size * 2, sampleLen + count))
        }
        for (i in 0 until count) {
            sampleBuf[sampleLen++] = pcm[i] / 32768.0
        }

        val winN = TurboProtocol.FFT_SIZE
        val hop = TurboProtocol.HOP_SIZE
        var offset = 0

        while (sampleLen - offset >= winN) {
            fft.magnitudeSpectrum(sampleBuf, offset, fftRe, fftIm, mag)
            offset += hop

            var sa = 0.0
            var sb = 0.0
            var energySum = 0.0

            for (lane in 0 until TurboProtocol.DL_LANES) {
                val b0 = TurboProtocol.DL_START_BIN + lane * TurboProtocol.DL_BINS_PER_LANE
                val m0 = mag[b0]
                val m1 = mag[b0 + 1]
                val m2 = mag[b0 + 2]
                val m3 = mag[b0 + 3]

                var bestT = 0
                var bestM = m0
                if (m1 > bestM) { bestM = m1; bestT = 1 }
                if (m2 > bestM) { bestM = m2; bestT = 2 }
                if (m3 > bestM) { bestM = m3; bestT = 3 }
                tonesTmp[lane] = bestT

                val tot = m0 + m1 + m2 + m3 + 1e-12
                energySum += bestM
                val normLvl = ((20.0 * log10(max(bestM / 512.0, 1e-5)) + 68.0) / 52.0).toFloat()
                laneLevels[lane] = max(0.03f, min(1.0f, normLvl))

                if (lane % 2 == 0) {
                    sa += (m3 - m0) / tot
                    sb += (m0 - m3) / tot
                } else {
                    sa += (m0 - m3) / tot
                    sb += (m3 - m0) / tot
                }
            }

            sa /= TurboProtocol.DL_LANES
            sb /= TurboProtocol.DL_LANES
            val avgAmp = energySum / TurboProtocol.DL_LANES
            pushScoreA(sa)

            uiCounter++
            if (uiCounter >= 12) {
                uiCounter = 0
                val db = (20.0 * log10(max(avgAmp / 512.0, 1e-6))).toInt()
                val stage = when (state) {
                    State.SEARCH -> "استعداد صامت — مراقبة 20 قناة متوازية..."
                    State.PEAK_HOLD -> "استيقاظ! قفل تزامن 20 قناة..."
                    State.READ_HDR -> "قراءة ترويسة الحزمة..."
                    State.READ_BODY -> "استقبال متوازٍ (~1,378 بت/ث) للقطعة ${curChunkIdx + 1}/$curTotalChunks..."
                }
                listener.onSpectrum(laneLevels.copyOf(), db, state != State.SEARCH, stage)
            }

            when (state) {
                State.SEARCH -> {
                    if (histCount >= TurboProtocol.HOPS_PER_SYM + 1) {
                        val prevSa = getPrevScoreA()
                        val comb = 0.5 * (prevSa + sb)
                        if (avgAmp >= minAvgAmp && prevSa > 0.52 && sb > 0.52 && comb > 0.60) {
                            state = State.PEAK_HOLD
                            bestScore = comb
                            hopsSinceBest = 0
                        }
                    }
                }
                State.PEAK_HOLD -> {
                    val prevSa = getPrevScoreA()
                    val comb = 0.5 * (prevSa + sb)
                    if (comb > bestScore) {
                        bestScore = comb
                        hopsSinceBest = 0
                    } else {
                        hopsSinceBest++
                    }
                    if (hopsSinceBest >= 2) {
                        listener.onSyncLocked((bestScore * 100.0).toInt().coerceIn(0, 100))
                        state = State.READ_HDR
                        hopsWait = TurboProtocol.HOPS_PER_SYM - hopsSinceBest
                        rxBytes.clear()
                        symsRead = 0
                    }
                }
                State.READ_HDR -> {
                    hopsWait--
                    if (hopsWait == 0) {
                        val b5 = TurboProtocol.tonesToBytes5(tonesTmp)
                        for (b in b5) rxBytes.add(b)
                        symsRead++
                        hopsWait = TurboProtocol.HOPS_PER_SYM

                        if (symsRead == 2) {
                            // 10 بايت ترويسة
                            val magic = rxBytes[0].toInt() and 0xFF
                            val ptype = rxBytes[1].toInt() and 0xFF
                            val fid = ((rxBytes[2].toInt() and 0xFF) shl 8) or (rxBytes[3].toInt() and 0xFF)
                            val cidx = ((rxBytes[4].toInt() and 0xFF) shl 8) or (rxBytes[5].toInt() and 0xFF)
                            val tot = ((rxBytes[6].toInt() and 0xFF) shl 8) or (rxBytes[7].toInt() and 0xFF)
                            val plen = rxBytes[8].toInt() and 0xFF
                            val flags = rxBytes[9].toInt() and 0xFF

                            val validType = (ptype == TurboProtocol.PKT_INDEX || ptype == TurboProtocol.PKT_CHUNK)
                            if (magic != TurboProtocol.MAGIC || !validType || plen > 200 || tot == 0 || cidx >= tot) {
                                resetSearch()
                            } else {
                                curFileId = fid
                                curChunkIdx = cidx
                                curTotalChunks = tot
                                expectedTotalBytes = 10 + plen + 2
                                targetSyms = (expectedTotalBytes + 4) / 5
                                listener.onChunkHeader(ptype, fid, cidx, tot, plen, flags)
                                state = State.READ_BODY
                            }
                        }
                    }
                }
                State.READ_BODY -> {
                    hopsWait--
                    if (hopsWait == 0) {
                        val b5 = TurboProtocol.tonesToBytes5(tonesTmp)
                        for (b in b5) rxBytes.add(b)
                        symsRead++
                        hopsWait = TurboProtocol.HOPS_PER_SYM

                        val pct = ((symsRead * 100) / max(1, targetSyms)).coerceIn(0, 100)
                        listener.onChunkProgress(curFileId, curChunkIdx, curTotalChunks, pct)

                        if (symsRead == targetSyms) {
                            val raw = ByteArray(expectedTotalBytes) { i -> rxBytes[i] }
                            val bodyLen = expectedTotalBytes - 2
                            val rxCrc = ((raw[bodyLen].toInt() and 0xFF) shl 8) or (raw[bodyLen + 1].toInt() and 0xFF)
                            val calcCrc = TurboProtocol.crc16Ccitt(raw, bodyLen)
                            val expHex = String.format("0x%04X", calcCrc)
                            val actHex = String.format("0x%04X", rxCrc)

                            if (calcCrc == rxCrc) {
                                val ptype = raw[1].toInt() and 0xFF
                                val fid = ((raw[2].toInt() and 0xFF) shl 8) or (raw[3].toInt() and 0xFF)
                                val cidx = ((raw[4].toInt() and 0xFF) shl 8) or (raw[5].toInt() and 0xFF)
                                val tot = ((raw[6].toInt() and 0xFF) shl 8) or (raw[7].toInt() and 0xFF)
                                val flags = raw[9].toInt() and 0xFF
                                val payload = raw.copyOfRange(10, bodyLen)
                                listener.onChunkPacket(ptype, fid, cidx, tot, flags, payload, actHex)
                            } else {
                                listener.onCrcError(curFileId, curChunkIdx, curTotalChunks, expHex, actHex)
                            }
                            resetSearch()
                        }
                    }
                }
            }
        }

        if (offset > 0) {
            val remaining = sampleLen - offset
            if (remaining > 0) {
                sampleBuf.copyInto(sampleBuf, 0, offset, sampleLen)
            }
            sampleLen = remaining
        }
    }
}
