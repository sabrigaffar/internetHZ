package com.spectral.browser

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Spectral-Audio v0.1/v0.2 — مطابق حرفياً لثوابت وخوارزميات server.py على الكمبيوتر.
 */
object SpectralProtocol {
    const val SAMPLE_RATE = 44100
    const val SHIFT_HZ = 35.0
    const val HOP_SAMPLES = 220
    const val HOPS_PER_BIT = 7
    const val BIT_SAMPLES = HOP_SAMPLES * HOPS_PER_BIT // 1540 (~34.92ms -> ~28.64 bps)
    const val WINDOW_SAMPLES = 1320

    const val ROOT_FREQ = 1000
    const val DUPLEX_OFFSET = 2500

    const val TYPE_INDEX = 0x01
    const val TYPE_FILE = 0x02
    const val TYPE_REQ_FILE = 0x10
    const val MAX_PAYLOAD = 220
    const val SILENCE_GAP_BITS = 10

    val SYNC_BYTES = byteArrayOf(0xAA.toByte(), 0xAA.toByte(), 0x7E.toByte())
    val SYNC_BITS: IntArray = bytesToBits(SYNC_BYTES)
    val HIST_LEN = (SYNC_BITS.size - 1) * HOPS_PER_BIT + 1 // 162

    fun typeLabel(pktType: Int): String = when (pktType) {
        TYPE_INDEX -> "فهرس (0x01)"
        TYPE_FILE -> "ملف (0x02)"
        TYPE_REQ_FILE -> "طلب ملف (0x10)"
        else -> "غير معروف (0x${pktType.toString(16)})"
    }

    fun crc8(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor (b.toInt() and 0xFF)
            for (i in 0 until 8) {
                crc = if ((crc and 0x80) != 0) {
                    ((crc shl 1) xor 0x07) and 0xFF
                } else {
                    (crc shl 1) and 0xFF
                }
            }
        }
        return crc
    }

    fun bytesToBits(data: ByteArray): IntArray {
        val out = IntArray(data.size * 8)
        var k = 0
        for (b in data) {
            val v = b.toInt() and 0xFF
            for (i in 7 downTo 0) {
                out[k++] = (v shr i) and 1
            }
        }
        return out
    }

    fun bitsToBytes(bits: List<Int>): ByteArray {
        val count = bits.size / 8
        val out = ByteArray(count)
        for (i in 0 until count) {
            var v = 0
            for (b in 0 until 8) {
                v = (v shl 1) or (if (bits[i * 8 + b] != 0) 1 else 0)
            }
            out[i] = v.toByte()
        }
        return out
    }

    fun buildPacketBits(pktType: Int, payload: ByteArray): List<Int?> {
        val p = if (payload.size > MAX_PAYLOAD) payload.copyOf(MAX_PAYLOAD) else payload
        val body = ByteArray(2 + p.size)
        body[0] = pktType.toByte()
        body[1] = p.size.toByte()
        p.copyInto(body, 2)

        val crc = crc8(body).toByte()
        val frame = ByteArray(SYNC_BYTES.size + body.size + 1)
        SYNC_BYTES.copyInto(frame, 0)
        body.copyInto(frame, SYNC_BYTES.size)
        frame[frame.size - 1] = crc

        val bits = ArrayList<Int?>(frame.size * 8 + SILENCE_GAP_BITS)
        for (bit in bytesToBits(frame)) {
            bits.add(bit)
        }
        repeat(SILENCE_GAP_BITS) { bits.add(null) }
        return bits
    }

    fun synthesizePacketPcm(
        centerFreq: Double,
        pktType: Int,
        payload: ByteArray,
        repeats: Int = 2,
        amplitude: Double = 0.85
    ): ShortArray {
        val packetBits = buildPacketBits(pktType, payload)
        val totalBits = packetBits.size * repeats
        val leadSilence = 2205
        val totalSamples = leadSilence + totalBits * BIT_SAMPLES + leadSilence
        val pcm = ShortArray(totalSamples)

        val f0 = centerFreq - SHIFT_HZ
        val f1 = centerFreq + SHIFT_HZ
        var phase = 0.0
        var pos = leadSilence

        repeat(repeats) {
            for (bit in packetBits) {
                if (bit == null) {
                    phase = 0.0
                    pos += BIT_SAMPLES
                } else {
                    val freq = if (bit == 1) f1 else f0
                    val dphi = 2.0 * PI * freq / SAMPLE_RATE
                    for (s in 0 until BIT_SAMPLES) {
                        phase += dphi
                        if (phase > 2.0 * PI) phase -= 2.0 * PI
                        val sampleVal = (sin(phase) * amplitude * 32767.0).toInt()
                        pcm[pos++] = sampleVal.coerceIn(-32767, 32767).toShort()
                    }
                }
            }
        }
        return pcm
    }
}

interface DemodListener {
    fun onSyncLocked(freq: Double, corr: Double, avgAmp: Double)
    fun onHeaderDecoded(freq: Double, pktType: Int, pktLen: Int)
    fun onProgress(freq: Double, pktType: Int, bytesReceived: Int, totalBytes: Int, stageLabel: String, peakAmp: Double)
    fun onPacket(freq: Double, pktType: Int, payload: ByteArray, crcByte: Int)
    fun onCrcError(freq: Double, pktType: Int, pktLen: Int, expectedCrc: Int, actualCrc: Int)
}

class ChannelDemodulator(
    val centerFreq: Double,
    private val minAmp: Double = 0.0005,
    private val listener: DemodListener
) {
    private val w0Cos = DoubleArray(SpectralProtocol.WINDOW_SAMPLES)
    private val w0Sin = DoubleArray(SpectralProtocol.WINDOW_SAMPLES)
    private val w1Cos = DoubleArray(SpectralProtocol.WINDOW_SAMPLES)
    private val w1Sin = DoubleArray(SpectralProtocol.WINDOW_SAMPLES)

    private var sampleBuf = DoubleArray(16384)
    private var sampleLen = 0

    private val softHist = DoubleArray(SpectralProtocol.HIST_LEN)
    private val ampHist = DoubleArray(SpectralProtocol.HIST_LEN)
    private var histCount = 0
    private var histWriteIdx = 0

    private enum class State { SEARCH, PEAK_HOLD, READ_HEADER, READ_PAYLOAD }
    private var state = State.SEARCH
    private var bestCorr = 0.0
    private var bestAvgAmp = 0.0
    private var hopsSinceBest = 0
    private var hopsWait = 0
    private val rxBits = ArrayList<Int>(2048)
    private var pktType = 0
    private var pktLen = 0
    private var targetBits = 0
    private var telemetryCounter = 0
    private var windowPeakAmp = 0.0

    init {
        val n = SpectralProtocol.WINDOW_SAMPLES
        val hann = DoubleArray(n) { i -> 0.5 - 0.5 * cos(2.0 * PI * i / (n - 1)) }
        var sumHann = 0.0
        for (v in hann) sumHann += v
        val norm = sumHann / 2.0

        val f0 = centerFreq - SpectralProtocol.SHIFT_HZ
        val f1 = centerFreq + SpectralProtocol.SHIFT_HZ
        for (i in 0 until n) {
            val t = i.toDouble() / SpectralProtocol.SAMPLE_RATE
            val a0 = 2.0 * PI * f0 * t
            val a1 = 2.0 * PI * f1 * t
            val w = hann[i] / norm
            w0Cos[i] = w * cos(a0)
            w0Sin[i] = -w * sin(a0)
            w1Cos[i] = w * cos(a1)
            w1Sin[i] = -w * sin(a1)
        }
    }

    private fun resetSearch() {
        state = State.SEARCH
        histCount = 0
        histWriteIdx = 0
        rxBits.clear()
        pktType = 0
        pktLen = 0
        targetBits = 0
    }

    private fun pushHist(soft: Double, amp: Double) {
        softHist[histWriteIdx] = soft
        ampHist[histWriteIdx] = amp
        histWriteIdx = (histWriteIdx + 1) % SpectralProtocol.HIST_LEN
        if (histCount < SpectralProtocol.HIST_LEN) histCount++
    }

    private fun computeSyncCorr(): Pair<Double, Double> {
        if (histCount < SpectralProtocol.HIST_LEN) return Pair(0.0, 0.0)
        val syncBits = SpectralProtocol.SYNC_BITS
        var corrSum = 0.0
        var ampSum = 0.0
        for (idx in syncBits.indices) {
            val pos = (histWriteIdx + idx * SpectralProtocol.HOPS_PER_BIT) % SpectralProtocol.HIST_LEN
            val s = softHist[pos]
            val a = ampHist[pos]
            corrSum += if (syncBits[idx] == 1) s else -s
            ampSum += a
        }
        return Pair(corrSum / syncBits.size, ampSum / syncBits.size)
    }

    private fun currentStageLabel(): String = when (state) {
        State.SEARCH -> "1/4 مسح التردد بحثاً عن التزامن..."
        State.PEAK_HOLD -> "2/4 تم التقاط إشارة التزامن (SYNC)..."
        State.READ_HEADER -> "3/4 قراءة ترويسة الحزمة (النوع والحجم)..."
        State.READ_PAYLOAD -> "4/4 جاري استلام ${SpectralProtocol.typeLabel(pktType)}..."
    }

    fun feed(pcm: ShortArray, count: Int) {
        if (count <= 0) return
        if (sampleLen + count > sampleBuf.size) {
            val newCap = max(sampleBuf.size * 2, sampleLen + count)
            sampleBuf = sampleBuf.copyOf(newCap)
        }
        for (i in 0 until count) {
            sampleBuf[sampleLen++] = pcm[i] / 32768.0
        }

        val winN = SpectralProtocol.WINDOW_SAMPLES
        val hop = SpectralProtocol.HOP_SAMPLES
        var offset = 0

        while (sampleLen - offset >= winN) {
            var re0 = 0.0
            var im0 = 0.0
            var re1 = 0.0
            var im1 = 0.0
            for (i in 0 until winN) {
                val x = sampleBuf[offset + i]
                re0 += x * w0Cos[i]
                im0 += x * w0Sin[i]
                re1 += x * w1Cos[i]
                im1 += x * w1Sin[i]
            }
            offset += hop

            val amp0 = hypot(re0, im0)
            val amp1 = hypot(re1, im1)
            val ampMax = max(amp0, amp1)
            if (ampMax > windowPeakAmp) windowPeakAmp = ampMax

            val soft = (amp1 - amp0) / (amp1 + amp0 + 1e-12)
            pushHist(soft, ampMax)

            telemetryCounter++
            if (telemetryCounter >= 20) {
                telemetryCounter = 0
                val bytesDone = if (state == State.READ_PAYLOAD) min(pktLen, rxBits.size / 8) else 0
                listener.onProgress(centerFreq, pktType, bytesDone, pktLen, currentStageLabel(), windowPeakAmp)
                windowPeakAmp = 0.0
            }

            when (state) {
                State.SEARCH -> {
                    val (corr, avgAmp) = computeSyncCorr()
                    if (avgAmp >= minAmp && corr >= 0.72) {
                        state = State.PEAK_HOLD
                        bestCorr = corr
                        bestAvgAmp = avgAmp
                        hopsSinceBest = 0
                    }
                }
                State.PEAK_HOLD -> {
                    val (corr, avgAmp) = computeSyncCorr()
                    if (avgAmp >= minAmp && corr > bestCorr) {
                        bestCorr = corr
                        bestAvgAmp = avgAmp
                        hopsSinceBest = 0
                    } else {
                        hopsSinceBest++
                    }
                    if (hopsSinceBest >= 2) {
                        listener.onSyncLocked(centerFreq, bestCorr, bestAvgAmp)
                        state = State.READ_HEADER
                        hopsWait = SpectralProtocol.HOPS_PER_BIT - hopsSinceBest
                        rxBits.clear()
                    }
                }
                State.READ_HEADER -> {
                    hopsWait--
                    if (hopsWait == 0) {
                        rxBits.add(if (soft > 0.0) 1 else 0)
                        hopsWait = SpectralProtocol.HOPS_PER_BIT
                        if (rxBits.size == 16) {
                            val hdr = SpectralProtocol.bitsToBytes(rxBits)
                            pktType = hdr[0].toInt() and 0xFF
                            pktLen = hdr[1].toInt() and 0xFF
                            val validType = pktType == SpectralProtocol.TYPE_INDEX ||
                                pktType == SpectralProtocol.TYPE_FILE ||
                                pktType == SpectralProtocol.TYPE_REQ_FILE
                            if (!validType || pktLen > SpectralProtocol.MAX_PAYLOAD) {
                                resetSearch()
                            } else {
                                listener.onHeaderDecoded(centerFreq, pktType, pktLen)
                                targetBits = (pktLen + 1) * 8
                                rxBits.clear()
                                state = State.READ_PAYLOAD
                            }
                        }
                    }
                }
                State.READ_PAYLOAD -> {
                    hopsWait--
                    if (hopsWait == 0) {
                        rxBits.add(if (soft > 0.0) 1 else 0)
                        hopsWait = SpectralProtocol.HOPS_PER_BIT

                        if (rxBits.size % 8 == 0 && rxBits.size < targetBits) {
                            val bytesDone = min(pktLen, rxBits.size / 8)
                            listener.onProgress(
                                centerFreq, pktType, bytesDone, pktLen,
                                currentStageLabel(), max(windowPeakAmp, ampMax)
                            )
                        }

                        if (rxBits.size == targetBits) {
                            val raw = SpectralProtocol.bitsToBytes(rxBits)
                            val payload = raw.copyOfRange(0, pktLen)
                            val rxCrc = raw[pktLen].toInt() and 0xFF
                            val body = ByteArray(2 + pktLen)
                            body[0] = pktType.toByte()
                            body[1] = pktLen.toByte()
                            payload.copyInto(body, 2)
                            val expected = SpectralProtocol.crc8(body)
                            if (expected == rxCrc) {
                                listener.onPacket(centerFreq, pktType, payload, rxCrc)
                            } else {
                                listener.onCrcError(centerFreq, pktType, pktLen, expected, rxCrc)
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
