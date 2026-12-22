package com.spectral.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class ProbeActivity : AppCompatActivity() {

    private lateinit var btnStartProbe: Button
    private lateinit var btnBackMain: Button
    private lateinit var btnCopyReport: Button
    private lateinit var tvProbeStatus: TextView
    private lateinit var pbProbe: ProgressBar
    private lateinit var probeSnrView: ProbeSnrView
    private lateinit var tvHeadlineResult: TextView
    private lateinit var tvProbeReport: TextView

    private val isRunning = AtomicBoolean(false)
    private var lastReportText: String = ""

    companion object {
        private const val REQ_AUDIO_PROBE = 202
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_probe)

        btnStartProbe = findViewById(R.id.btnStartProbe)
        btnBackMain = findViewById(R.id.btnBackMain)
        btnCopyReport = findViewById(R.id.btnCopyReport)
        tvProbeStatus = findViewById(R.id.tvProbeStatus)
        pbProbe = findViewById(R.id.pbProbe)
        probeSnrView = findViewById(R.id.probeSnrView)
        tvHeadlineResult = findViewById(R.id.tvHeadlineResult)
        tvProbeReport = findViewById(R.id.tvProbeReport)

        btnBackMain.setOnClickListener { finish() }

        btnStartProbe.setOnClickListener {
            if (isRunning.get()) {
                isRunning.set(false)
                resetUiToIdle("تم إيقاف القياس.")
            } else {
                checkPermissionAndStartProbe()
            }
        }

        btnCopyReport.setOnClickListener {
            if (lastReportText.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SpectralProbeReport", lastReportText))
                Toast.makeText(this, "تم نسخ التقرير! الصقه الآن في المحادثة.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning.set(false)
    }

    private fun checkPermissionAndStartProbe() {
        val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!ok) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PROBE)
            return
        }
        startProbeCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PROBE && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startProbeCapture()
        } else {
            Toast.makeText(this, "إذن الميكروفون مطلوب لتشغيل المسبار", Toast.LENGTH_LONG).show()
        }
    }

    private fun resetUiToIdle(msg: String) {
        runOnUiThread {
            btnStartProbe.text = "بدء القياس (انتظار الكمبيوتر)"
            btnStartProbe.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
            tvProbeStatus.text = "الحالة: $msg"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startProbeCapture() {
        if (isRunning.getAndSet(true)) return

        btnStartProbe.text = "إلغاء القياس"
        btnStartProbe.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
        btnCopyReport.isEnabled = false
        pbProbe.progress = 0
        probeSnrView.reset()
        tvHeadlineResult.text = "النتيجة السريعة: بانتظار نبضة الإيقاظ من الكمبيوتر..."
        tvProbeStatus.text = "الحالة: فتح الميكروفون الاستيريو (Stereo 44.1 kHz)..."

        thread(name = "AcousticProbeThread") {
            val sources = listOf(
                MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
                MediaRecorder.AudioSource.CAMCORDER to "CAMCORDER",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )

            var recorder: AudioRecord? = null
            var stereoOpened = false
            var chosenName = ""

            // Try Stereo first (to test 2x2 Acoustic MIMO), then fallback to Mono
            outer@ for (wantStereo in listOf(true, false)) {
                val chMask = if (wantStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
                val minBuf = AudioRecord.getMinBufferSize(ProbeAnalyzer.SAMPLE_RATE, chMask, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) continue
                val bufBytes = maxOf(minBuf * 2, 16384)
                for ((src, name) in sources) {
                    try {
                        val rec = AudioRecord(src, ProbeAnalyzer.SAMPLE_RATE, chMask, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                        if (rec.state == AudioRecord.STATE_INITIALIZED) {
                            recorder = rec
                            stereoOpened = wantStereo
                            chosenName = "$name (${if (wantStereo) "Stereo 2-Mic" else "Mono 1-Mic"})"
                            break@outer
                        } else {
                            rec.release()
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            if (recorder == null) {
                isRunning.set(false)
                resetUiToIdle("فشل فتح الميكروفون.")
                return@thread
            }

            runOnUiThread {
                tvProbeStatus.text = "الحالة: بانتظار نبضة الإيقاظ (1809+3618 Hz) عبر $chosenName..."
            }

            val channels = if (stereoOpened) 2 else 1
            val readShorts = ShortArray(1024 * channels)
            val totalCap = ProbeAnalyzer.RECORD_AFTER_BEACON_SAMPLES
            val ch1Rec = DoubleArray(totalCap)
            val ch2Rec = DoubleArray(totalCap)

            // Ring buffer for pre-trigger lookback (4096 frames ~93ms)
            val ringSize = 4096
            val ring1 = DoubleArray(ringSize)
            val ring2 = DoubleArray(ringSize)
            var ringPos = 0

            val detectWin = DoubleArray(ProbeAnalyzer.FFT_SIZE)
            val fft = ComplexFft1024()
            val tmpRe = DoubleArray(ProbeAnalyzer.FFT_SIZE)
            val tmpIm = DoubleArray(ProbeAnalyzer.FFT_SIZE)

            var triggered = false
            var consecutiveHits = 0
            var recCount = 0
            var hopAccum = 0

            try {
                recorder.startRecording()
                while (isRunning.get()) {
                    val got = recorder.read(readShorts, 0, readShorts.size)
                    if (got <= 0) continue
                    val frames = got / channels

                    for (f in 0 until frames) {
                        val s1 = readShorts[f * channels] / 32768.0
                        val s2 = if (stereoOpened) readShorts[f * channels + 1] / 32768.0 else s1

                        if (!triggered) {
                            ring1[ringPos] = s1
                            ring2[ringPos] = s2
                            ringPos = (ringPos + 1) % ringSize
                            hopAccum++

                            if (hopAccum >= 256) {
                                hopAccum = 0
                                // Copy last 1024 samples from ring1 into detectWin
                                val startRing = (ringPos - ProbeAnalyzer.FFT_SIZE + ringSize) % ringSize
                                for (i in 0 until ProbeAnalyzer.FFT_SIZE) {
                                    detectWin[i] = ring1[(startRing + i) % ringSize]
                                }
                                val (hit, _) = ProbeAnalyzer.isBeaconWindow(fft, detectWin, 0, tmpRe, tmpIm)
                                if (hit) {
                                    consecutiveHits++
                                } else {
                                    consecutiveHits = 0
                                }

                                if (consecutiveHits >= 6) {
                                    triggered = true
                                    // Copy lookback (~46ms = 2048 frames) so t=0 aligns cleanly near beacon start
                                    val lookback = 2048
                                    val lbStart = (ringPos - lookback + ringSize) % ringSize
                                    for (i in 0 until lookback) {
                                        ch1Rec[recCount] = ring1[(lbStart + i) % ringSize]
                                        ch2Rec[recCount] = ring2[(lbStart + i) % ringSize]
                                        recCount++
                                    }
                                    runOnUiThread {
                                        tvProbeStatus.text = "الحالة: تم التقاط الإيقاظ! جاري تسجيل المسح (4.7 ثانية)..."
                                        pbProbe.progress = 5
                                    }
                                }
                            }
                        } else {
                            if (recCount < totalCap) {
                                ch1Rec[recCount] = s1
                                ch2Rec[recCount] = s2
                                recCount++
                            }
                        }
                    }

                    if (triggered) {
                        val pct = min(98, (recCount * 100) / totalCap)
                        val stageDesc = when {
                            pct < 28 -> "1/3 قياس أرضية الضوضاء الصامتة..."
                            pct < 62 -> "2/3 مسح السماعة اليسرى (300 Hz - 20 kHz)..."
                            else -> "3/3 مسح السماعة اليمنى وحساب MIMO..."
                        }
                        runOnUiThread {
                            pbProbe.progress = pct
                            tvProbeStatus.text = "الحالة: $stageDesc ($pct%)"
                        }
                        if (recCount >= totalCap) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvProbeReport.text = "حدث خطأ أثناء التسجيل: ${e.message}"
                }
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
            }

            val completed = triggered && recCount >= totalCap && isRunning.get()
            isRunning.set(false)

            if (!completed) {
                resetUiToIdle("تم إلغاء القياس قبل اكتماله.")
                return@thread
            }

            runOnUiThread {
                tvProbeStatus.text = "الحالة: جاري تحليل الطيف وحساب السقف الفيزيائي..."
                pbProbe.progress = 99
            }

            val report = ProbeAnalyzer.analyze(
                ch1 = ch1Rec,
                ch2 = ch2Rec,
                totalFrames = recCount,
                stereoOpened = stereoOpened,
                audioSourceName = chosenName
            )

            val snrArr = FloatArray(report.bands.size) { i -> report.bands[i].avgSnrDb.toFloat() }
            val headline = if (report.trueStereoMics) {
                String.format(
                    Locale.US,
                    "السقف العملي: %.1f kbps (SISO) | %.1f kbps (2×2 MIMO) | انزلاق %+.1f ppm",
                    report.sisoPracticalKbps, report.mimoPracticalKbps, report.clockDriftPpm
                )
            } else {
                String.format(
                    Locale.US,
                    "السقف العملي: %.1f kbps (SISO أحادي) | انزلاق الساعة %+.1f ppm",
                    report.sisoPracticalKbps, report.clockDriftPpm
                )
            }

            runOnUiThread {
                lastReportText = report.summaryText
                pbProbe.progress = 100
                probeSnrView.setBandSnrs(snrArr)
                tvHeadlineResult.text = headline
                tvProbeReport.text = report.summaryText
                btnCopyReport.isEnabled = true
                btnStartProbe.text = "إعادة القياس"
                btnStartProbe.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
                tvProbeStatus.text = "الحالة: ✓ اكتمل القياس! اضغط 'نسخ التقرير' وأرسله لنبني عليه المحرك."
            }
        }
    }
}
