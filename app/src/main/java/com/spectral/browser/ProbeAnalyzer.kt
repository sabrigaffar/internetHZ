package com.spectral.browser

import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class BandMetric(
    val label: String,
    val avgSnrDb: Double,
    val bestModulation: String,
    val sisoPracticalKbps: Double,
    val mimoPracticalKbps: Double,
    val avgRho: Double
)

data class ProbeReport(
    val audioSourceName: String,
    val stereoRequestedOk: Boolean,
    val trueStereoMics: Boolean,
    val micDiffRatio: Double,
    val leftRmsDb: Double,
    val rightRmsDb: Double,
    val echoDropDb: Double,
    val echoVerdict: String,
    val clockDriftPpm: Double,
    val sisoShannonKbps: Double,
    val mimoShannonKbps: Double,
    val sisoPracticalKbps: Double,
    val mimoPracticalKbps: Double,
    val avgSpatialRho: Double,
    val bands: List<BandMetric>,
    val summaryText: String
)

class ComplexFft1024 {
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

    fun compute(input: DoubleArray, offset: Int, outRe: DoubleArray, outIm: DoubleArray) {
        for (i in 0 until n) {
            val j = bitRev[i]
            outRe[j] = input[offset + i]
            outIm[j] = 0.0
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
                    val tRe = outRe[j + half] * c - outIm[j + half] * s
                    val tIm = outRe[j + half] * s + outIm[j + half] * c
                    outRe[j + half] = outRe[j] - tRe
                    outIm[j + half] = outIm[j] - tIm
                    outRe[j] += tRe
                    outIm[j] += tIm
                    k += step
                }
                i += size
            }
            size = size shl 1
        }
    }

    fun computeComplexInPlace(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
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
    }

    /**
     * Exact equivalent of numpy.fft.irfft(halfSpec, n=1024) using Hermitian symmetry + FFT(conj(X))/N.
     */
    fun inverseRealHalf(
        halfRe: DoubleArray,
        halfIm: DoubleArray,
        workRe: DoubleArray,
        workIm: DoubleArray,
        outReal: DoubleArray
    ) {
        workRe[0] = halfRe[0]
        workIm[0] = 0.0
        val half = n / 2
        workRe[half] = halfRe[half]
        workIm[half] = 0.0
        for (k in 1 until half) {
            val r = halfRe[k]
            val imVal = halfIm[k]
            workRe[k] = r
            workIm[k] = -imVal
            workRe[n - k] = r
            workIm[n - k] = imVal
        }
        computeComplexInPlace(workRe, workIm)
        val invN = 1.0 / n.toDouble()
        for (i in 0 until n) {
            outReal[i] = workRe[i] * invN
        }
    }
}

object ProbeAnalyzer {
    const val SAMPLE_RATE = 44100
    const val FFT_SIZE = 1024
    const val BIN_HZ = SAMPLE_RATE.toDouble() / FFT_SIZE.toDouble() // 43.06640625
    const val BEACON_BIN_1 = 42 // ~1809 Hz
    const val BEACON_BIN_2 = 84 // ~3618 Hz
    const val RECORD_AFTER_BEACON_SAMPLES = (4.65 * SAMPLE_RATE).toInt() // ~205,065 frames

    private const val OFDM_EFFICIENCY = 0.66 // CP + Pilots + FEC overhead

    private fun log2(x: Double): Double = ln(x) / ln(2.0)

    private fun qamBits(snrLin: Double): Double {
        val db = 10.0 * log10(max(snrLin, 1e-6))
        return when {
            db >= 28.0 -> 8.0 // 256-QAM
            db >= 22.0 -> 6.0 // 64-QAM
            db >= 16.0 -> 4.0 // 16-QAM
            db >= 10.0 -> 2.0 // QPSK
            db >= 6.0 -> 1.0  // BPSK
            else -> 0.0
        }
    }

    private fun modNameForDb(db: Double): String = when {
        db >= 28.0 -> "256-QAM"
        db >= 22.0 -> "64-QAM"
        db >= 16.0 -> "16-QAM"
        db >= 10.0 -> "QPSK"
        db >= 6.0 -> "BPSK"
        else -> "ضعيف"
    }

    /**
     * يحلل نافذة 1024 عينة لاكتشاف نبضة إيقاظ المسبار (1809 Hz + 3618 Hz).
     */
    fun isBeaconWindow(
        fft: ComplexFft1024,
        monoBuf: DoubleArray,
        offset: Int,
        tmpRe: DoubleArray,
        tmpIm: DoubleArray
    ): Pair<Boolean, Double> {
        fft.compute(monoBuf, offset, tmpRe, tmpIm)
        var b1 = 0.0
        var b2 = 0.0
        var totalE = 1e-12
        for (b in 6..240) {
            val e = tmpRe[b] * tmpRe[b] + tmpIm[b] * tmpIm[b]
            totalE += e
            if (b in (BEACON_BIN_1 - 1)..(BEACON_BIN_1 + 1)) b1 += e
            if (b in (BEACON_BIN_2 - 1)..(BEACON_BIN_2 + 1)) b2 += e
        }
        val ratio = (b1 + b2) / totalE
        val bothStrong = b1 > 0.08 * totalE && b2 > 0.08 * totalE
        val amp = sqrt((b1 + b2) / (FFT_SIZE.toDouble() * FFT_SIZE.toDouble()))
        return Pair(ratio > 0.35 && bothStrong && amp > 0.004, amp)
    }

    fun analyze(
        ch1: DoubleArray,
        ch2: DoubleArray,
        totalFrames: Int,
        stereoOpened: Boolean,
        audioSourceName: String
    ): ProbeReport {
        val fft = ComplexFft1024()
        val halfBins = FFT_SIZE / 2 + 1

        // 1. Check real hardware stereo independence during Left burst (1.60s - 2.60s)
        val sL0 = min(totalFrames - FFT_SIZE, (1.60 * SAMPLE_RATE).toInt())
        val sL1 = min(totalFrames, (2.60 * SAMPLE_RATE).toInt())
        var diffSq = 0.0
        var c1Sq = 0.0
        var cnt = 0
        for (i in sL0 until sL1) {
            val d = ch1[i] - ch2[i]
            diffSq += d * d
            c1Sq += ch1[i] * ch1[i]
            cnt++
        }
        val leftRms = sqrt(c1Sq / max(1, cnt))
        val diffRatio = if (stereoOpened) sqrt(diffSq / max(1, cnt)) / (leftRms + 1e-12) else 0.0
        val trueStereoMics = stereoOpened && diffRatio > 0.03

        // Right burst RMS (3.30s - 4.30s)
        val sR0 = min(totalFrames - FFT_SIZE, (3.30 * SAMPLE_RATE).toInt())
        val sR1 = min(totalFrames, (4.30 * SAMPLE_RATE).toInt())
        var rSq = 0.0
        var rCnt = 0
        for (i in sR0 until sR1) {
            rSq += ch1[i] * ch1[i]
            rCnt++
        }
        val rightRms = sqrt(rSq / max(1, rCnt))
        val leftRmsDb = 20.0 * log10(max(leftRms, 1e-6))
        val rightRmsDb = 20.0 * log10(max(rightRms, 1e-6))

        // Echo decay check right after Left burst ends at 2.80s (measure 2.83s - 2.95s)
        val sE0 = min(totalFrames - 100, (2.83 * SAMPLE_RATE).toInt())
        val sE1 = min(totalFrames, (2.95 * SAMPLE_RATE).toInt())
        var eSq = 0.0
        var eCnt = 0
        for (i in sE0 until sE1) {
            eSq += ch1[i] * ch1[i]
            eCnt++
        }
        val echoRms = sqrt(eSq / max(1, eCnt))
        val echoDropDb = 20.0 * log10((leftRms + 1e-9) / (echoRms + 1e-9))
        val echoVerdict = when {
            echoDropDb >= 20.0 -> "ممتاز (صدى قصير — يسمح بـ CP=64)"
            echoDropDb >= 12.0 -> "جيد (صدى متوسط — يفضّل CP=128)"
            else -> "صدى مرتفع (يفضّل CP=256)"
        }

        // Helper to extract FFT frame arrays for a time window
        fun extractWindow(tStart: Double, tEnd: Double): Array<DoubleArray> {
            val a0 = max(0, min(totalFrames - FFT_SIZE, (tStart * SAMPLE_RATE).toInt()))
            val a1 = max(a0 + FFT_SIZE, min(totalFrames, (tEnd * SAMPLE_RATE).toInt()))
            val nFrames = max(1, (a1 - a0) / FFT_SIZE)
            // Flatten [frame * halfBins + bin] for ch1Re, ch1Im, ch2Re, ch2Im
            val r1 = DoubleArray(nFrames * halfBins)
            val i1 = DoubleArray(nFrames * halfBins)
            val r2 = DoubleArray(nFrames * halfBins)
            val i2 = DoubleArray(nFrames * halfBins)
            val tmpRe = DoubleArray(FFT_SIZE)
            val tmpIm = DoubleArray(FFT_SIZE)
            for (k in 0 until nFrames) {
                val off = a0 + k * FFT_SIZE
                fft.compute(ch1, off, tmpRe, tmpIm)
                val baseIdx = k * halfBins
                for (b in 0 until halfBins) {
                    r1[baseIdx + b] = tmpRe[b]
                    i1[baseIdx + b] = tmpIm[b]
                }
                if (trueStereoMics) {
                    fft.compute(ch2, off, tmpRe, tmpIm)
                    for (b in 0 until halfBins) {
                        r2[baseIdx + b] = tmpRe[b]
                        i2[baseIdx + b] = tmpIm[b]
                    }
                }
            }
            return arrayOf(r1, i1, r2, i2, doubleArrayOf(nFrames.toDouble()))
        }

        val noiseW = extractWindow(0.55, 1.25)
        val leftW = extractWindow(1.60, 2.60)
        val rightW = extractWindow(3.30, 4.30)

        val nFramesN = noiseW[4][0].toInt()
        val nFramesL = leftW[4][0].toInt()
        val nFramesR = rightW[4][0].toInt()

        // Noise PSD per bin
        val pn1 = DoubleArray(halfBins) { 1e-12 }
        val pn2 = DoubleArray(halfBins) { 1e-12 }
        for (b in 0 until halfBins) {
            var s1 = 0.0
            var s2 = 0.0
            for (k in 0 until nFramesN) {
                val idx = k * halfBins + b
                s1 += noiseW[0][idx] * noiseW[0][idx] + noiseW[1][idx] * noiseW[1][idx]
                if (trueStereoMics) {
                    s2 += noiseW[2][idx] * noiseW[2][idx] + noiseW[3][idx] * noiseW[3][idx]
                }
            }
            pn1[b] = s1 / nFramesN + 1e-12
            pn2[b] = if (trueStereoMics) (s2 / nFramesN + 1e-12) else pn1[b]
        }

        // Clock drift (ppm) from phase advance between consecutive Left frames across 1-6 kHz (bins 24..140)
        var sumW = 0.0
        var sumWX = 0.0
        var sumWY = 0.0
        var sumWXX = 0.0
        var sumWXY = 0.0
        var prevAng = 0.0
        var unwrapped = 0.0
        var firstDriftBin = true

        if (nFramesL >= 3) {
            for (b in 24..140) {
                var reSum = 0.0
                var imSum = 0.0
                var pSum = 0.0
                for (k in 0 until nFramesL - 1) {
                    val idx0 = k * halfBins + b
                    val idx1 = (k + 1) * halfBins + b
                    val x0r = leftW[0][idx0]
                    val x0i = leftW[1][idx0]
                    val x1r = leftW[0][idx1]
                    val x1i = leftW[1][idx1]
                    // X[k+1] * conj(X[k])
                    reSum += x1r * x0r + x1i * x0i
                    imSum += x1i * x0r - x1r * x0i
                    pSum += x0r * x0r + x0i * x0i
                }
                val snrB = (pSum / (nFramesL - 1)) / pn1[b]
                if (snrB > 10.0) {
                    val ang = atan2(imSum, reSum)
                    if (firstDriftBin) {
                        prevAng = ang
                        unwrapped = ang
                        firstDriftBin = false
                    } else {
                        var delta = ang - prevAng
                        while (delta > PI) delta -= 2.0 * PI
                        while (delta < -PI) delta += 2.0 * PI
                        unwrapped += delta
                        prevAng = ang
                    }
                    val w = min(snrB, 1000.0)
                    val x = b.toDouble()
                    sumW += w
                    sumWX += w * x
                    sumWY += w * unwrapped
                    sumWXX += w * x * x
                    sumWXY += w * x * unwrapped
                }
            }
        }
        val denom = sumW * sumWXX - sumWX * sumWX
        val slopeRadPerBin = if (absVal(denom) > 1e-9) (sumW * sumWXY - sumWX * sumWY) / denom else 0.0
        val clockDriftPpm = -(slopeRadPerBin / (2.0 * PI)) * 1e6

        // 6-Band SNR & SISO/MIMO Capacity calculation
        val bandDefs = listOf(
            Triple("0.3 - 2.0 kHz", 7, 46),
            Triple("2.0 - 5.0 kHz", 47, 116),
            Triple("5.0 - 8.0 kHz", 117, 185),
            Triple("8.0 - 12.0 kHz", 186, 278),
            Triple("12.0 - 16.0 kHz", 279, 371),
            Triple("16.0 - 20.0 kHz", 372, 464)
        )

        var totalSisoShannon = 0.0
        var totalMimoShannon = 0.0
        var totalSisoPrac = 0.0
        var totalMimoPrac = 0.0
        var globalRhoSum = 0.0
        var globalRhoCnt = 0
        val bandMetrics = ArrayList<BandMetric>(6)

        for ((label, b0, b1) in bandDefs) {
            var snrDbSum = 0.0
            var binCnt = 0
            var bandSisoPrac = 0.0
            var bandMimoPrac = 0.0
            var bandRhoSum = 0.0
            var bandRhoCnt = 0

            for (b in b0..b1) {
                val invSqrtN1 = 1.0 / sqrt(pn1[b])
                val invSqrtN2 = 1.0 / sqrt(pn2[b])

                var pl1 = 0.0; var pl2 = 0.0; var cl12r = 0.0; var cl12i = 0.0
                for (k in 0 until nFramesL) {
                    val idx = k * halfBins + b
                    val y1r = leftW[0][idx] * invSqrtN1
                    val y1i = leftW[1][idx] * invSqrtN1
                    pl1 += y1r * y1r + y1i * y1i
                    if (trueStereoMics) {
                        val y2r = leftW[2][idx] * invSqrtN2
                        val y2i = leftW[3][idx] * invSqrtN2
                        pl2 += y2r * y2r + y2i * y2i
                        cl12r += y1r * y2r + y1i * y2i
                        cl12i += y1i * y2r - y1r * y2i
                    }
                }
                val gl1 = max(0.0, pl1 / nFramesL - 1.0)
                val gl2 = if (trueStereoMics) max(0.0, pl2 / nFramesL - 1.0) else 0.0

                var pr1 = 0.0; var pr2 = 0.0; var cr12r = 0.0; var cr12i = 0.0
                for (k in 0 until nFramesR) {
                    val idx = k * halfBins + b
                    val y1r = rightW[0][idx] * invSqrtN1
                    val y1i = rightW[1][idx] * invSqrtN1
                    pr1 += y1r * y1r + y1i * y1i
                    if (trueStereoMics) {
                        val y2r = rightW[2][idx] * invSqrtN2
                        val y2i = rightW[3][idx] * invSqrtN2
                        pr2 += y2r * y2r + y2i * y2i
                        cr12r += y1r * y2r + y1i * y2i
                        cr12i += y1i * y2r - y1r * y2i
                    }
                }
                val gr1 = max(0.0, pr1 / nFramesR - 1.0)
                val gr2 = if (trueStereoMics) max(0.0, pr2 / nFramesR - 1.0) else 0.0

                val gammaBest = max(gl1, gr1)
                val snrDb = 10.0 * log10(max(gammaBest, 1e-4))
                snrDbSum += snrDb
                binCnt++

                val cSiso = log2(1.0 + gammaBest)
                totalSisoShannon += cSiso * BIN_HZ
                val bpSiso = qamBits(gammaBest) * BIN_HZ * OFDM_EFFICIENCY
                totalSisoPrac += bpSiso
                bandSisoPrac += bpSiso

                val gammaL = gl1 + gl2
                val gammaR = gr1 + gr2
                var cMimo = cSiso
                var bpMimo = bpSiso

                if (trueStereoMics && gammaL > 2.0 && gammaR > 2.0) {
                    val angL = -atan2(cl12i, cl12r)
                    val angR = -atan2(cr12i, cr12r)
                    val normL = sqrt(gammaL + 1e-12)
                    val normR = sqrt(gammaR + 1e-12)

                    val ul0r = sqrt(gl1) / normL
                    val ul1r = (sqrt(gl2) * cos(angL)) / normL
                    val ul1i = (sqrt(gl2) * sin(angL)) / normL

                    val ur0r = sqrt(gr1) / normR
                    val ur1r = (sqrt(gr2) * cos(angR)) / normR
                    val ur1i = (sqrt(gr2) * sin(angR)) / normR

                    // Inner product conj(uL) . uR
                    val dotR = ul0r * ur0r + (ul1r * ur1r + ul1i * ur1i)
                    val dotI = ul1r * ur1i - ul1i * ur1r
                    val rho = min(1.0, max(0.0, hypot(dotR, dotI)))

                    bandRhoSum += rho
                    bandRhoCnt++
                    globalRhoSum += rho
                    globalRhoCnt++

                    val detVal = (1.0 + gammaL) * (1.0 + gammaR) - gammaL * gammaR * rho * rho
                    cMimo = log2(max(1.0, detVal))

                    val tr = gammaL + gammaR
                    val detH = gammaL * gammaR * max(0.0, 1.0 - rho * rho)
                    val disc = sqrt(max(0.0, tr * tr - 4.0 * detH))
                    val lam1 = 0.5 * (tr + disc)
                    val lam2 = 0.5 * (tr - disc)
                    bpMimo = (qamBits(lam1) + qamBits(lam2)) * BIN_HZ * OFDM_EFFICIENCY
                }

                totalMimoShannon += cMimo * BIN_HZ
                totalMimoPrac += bpMimo
                bandMimoPrac += bpMimo
            }

            val avgSnr = snrDbSum / max(1, binCnt)
            val avgRho = if (bandRhoCnt > 0) bandRhoSum / bandRhoCnt else 1.0
            bandMetrics.add(
                BandMetric(
                    label = label,
                    avgSnrDb = avgSnr,
                    bestModulation = modNameForDb(avgSnr),
                    sisoPracticalKbps = bandSisoPrac / 1000.0,
                    mimoPracticalKbps = bandMimoPrac / 1000.0,
                    avgRho = avgRho
                )
            )
        }

        val sisoShanK = totalSisoShannon / 1000.0
        val mimoShanK = totalMimoShannon / 1000.0
        val sisoPracK = totalSisoPrac / 1000.0
        val mimoPracK = totalMimoPrac / 1000.0
        val avgRho = if (globalRhoCnt > 0) globalRhoSum / globalRhoCnt else 1.0
        val mimoGain = if (sisoPracK > 0.1) mimoPracK / sisoPracK else 1.0

        val sb = StringBuilder()
        sb.append("=== تقرير مسبار السقف الفيزيائي (Spectral Probe v1.2) ===\n")
        sb.append("• مصدر الميكروفون: $audioSourceName\n")
        sb.append("• دعم الاستيريو (MIMO): ")
        sb.append(
            when {
                trueStereoMics -> String.format(Locale.US, "ميكروفونان مستقلان ✓ (فرق %.0f%% | ارتباط مكاني ρ=%.2f)\n", diffRatio * 100.0, avgRho)
                stereoOpened -> "ميكروفون واحد مكرر (لا يدعم 2x2 MIMO — سنستخدم SISO)\n"
                else -> "أحادي القناة (Mono — سنستخدم SISO)\n"
            }
        )
        sb.append(String.format(Locale.US, "• قوة السماعتين: اليسار %.1f dB | اليمين %.1f dB\n", leftRmsDb, rightRmsDb))
        sb.append(String.format(Locale.US, "• صدى الغرفة: هبوط %.1f dB (%s)\n", echoDropDb, echoVerdict))
        sb.append(String.format(Locale.US, "• انزلاق الساعة (Clock Drift): %+.1f ppm\n", clockDriftPpm))
        sb.append("------------------------------------------------------\n")
        sb.append(String.format(Locale.US, "★ السقف العملي (قناة واحدة SISO): %.1f kbps (شانون: %.1f kbps)\n", sisoPracK, sisoShanK))
        if (trueStereoMics) {
            sb.append(String.format(Locale.US, "★ السقف العملي (2x2 MIMO): %.1f kbps (مكسب %.2f× | شانون: %.1f kbps)\n", mimoPracK, mimoGain, mimoShanK))
        }
        sb.append("------------------------------------------------------\n")
        sb.append("تفاصيل النطاقات (300 Hz - 20 kHz):\n")
        for (bm in bandMetrics) {
            sb.append(
                String.format(
                    Locale.US,
                    "• %-15s | SNR: %4.1f dB | %-7s | SISO: %4.1f kbps",
                    bm.label, bm.avgSnrDb, bm.bestModulation, bm.sisoPracticalKbps
                )
            )
            if (trueStereoMics) {
                sb.append(String.format(Locale.US, " | MIMO: %4.1f (ρ=%.2f)", bm.mimoPracticalKbps, bm.avgRho))
            }
            sb.append("\n")
        }

        return ProbeReport(
            audioSourceName = audioSourceName,
            stereoRequestedOk = stereoOpened,
            trueStereoMics = trueStereoMics,
            micDiffRatio = diffRatio,
            leftRmsDb = leftRmsDb,
            rightRmsDb = rightRmsDb,
            echoDropDb = echoDropDb,
            echoVerdict = echoVerdict,
            clockDriftPpm = clockDriftPpm,
            sisoShannonKbps = sisoShanK,
            mimoShannonKbps = mimoShanK,
            sisoPracticalKbps = sisoPracK,
            mimoPracticalKbps = mimoPracK,
            avgSpatialRho = avgRho,
            bands = bandMetrics,
            summaryText = sb.toString()
        )
    }

    private fun absVal(x: Double): Double = if (x < 0.0) -x else x
}
