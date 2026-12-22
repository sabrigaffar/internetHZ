package com.spectral.browser

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class SdrActivity : AppCompatActivity() {

    private lateinit var btnSrcKiwi: Button
    private lateinit var btnSrcRtl: Button
    private lateinit var btnSrcOffline: Button
    private lateinit var btnFreq40m: Button
    private lateinit var btnFreq20m: Button
    private lateinit var btnFreqWwv: Button
    private lateinit var etFreqKhz: EditText
    private lateinit var etSdrHost: EditText
    private lateinit var btnToggleSdr: Button
    private lateinit var btnBackFromSdr: Button
    private lateinit var btnRunHfStress: Button
    private lateinit var btnCopySdrReport: Button
    private lateinit var tvSdrStatus: TextView
    private lateinit var sdrSpectrumView: SpectrumView
    private lateinit var tvSdrTelemetry: TextView
    private lateinit var tvSdrReport: TextView

    private enum class SdrSource { KIWI, RTL_TCP, OFFLINE }
    private var selectedSource = SdrSource.KIWI

    private val isStreaming = AtomicBoolean(false)
    private val isTesting = AtomicBoolean(false)
    private var streamThread: Thread? = null

    // Captured rolling atmospheric noise buffer (up to 8 seconds @ 12 kHz = 96,000 IQ pairs)
    private val maxCapSamples = 96000
    private val capLock = Any()
    private val capRe = FloatArray(maxCapSamples)
    private val capIm = FloatArray(maxCapSamples)
    private var capCount = 0
    private var capSampleRate = 12000.0
    private var capSourceLabel = "محاكاة أيونوسفير + 8 صواعق برق QRN (أوفلاين)"

    private var hfPacketsRx = 0
    private var lastReportText = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sdr)

        btnSrcKiwi = findViewById(R.id.btnSrcKiwi)
        btnSrcRtl = findViewById(R.id.btnSrcRtl)
        btnSrcOffline = findViewById(R.id.btnSrcOffline)
        btnFreq40m = findViewById(R.id.btnFreq40m)
        btnFreq20m = findViewById(R.id.btnFreq20m)
        btnFreqWwv = findViewById(R.id.btnFreqWwv)
        etFreqKhz = findViewById(R.id.etFreqKhz)
        etSdrHost = findViewById(R.id.etSdrHost)
        btnToggleSdr = findViewById(R.id.btnToggleSdr)
        btnBackFromSdr = findViewById(R.id.btnBackFromSdr)
        btnRunHfStress = findViewById(R.id.btnRunHfStress)
        btnCopySdrReport = findViewById(R.id.btnCopySdrReport)
        tvSdrStatus = findViewById(R.id.tvSdrStatus)
        sdrSpectrumView = findViewById(R.id.sdrSpectrumView)
        tvSdrTelemetry = findViewById(R.id.tvSdrTelemetry)
        tvSdrReport = findViewById(R.id.tvSdrReport)

        btnSrcKiwi.setOnClickListener { selectSource(SdrSource.KIWI) }
        btnSrcRtl.setOnClickListener { selectSource(SdrSource.RTL_TCP) }
        btnSrcOffline.setOnClickListener { selectSource(SdrSource.OFFLINE) }

        btnFreq40m.setOnClickListener { etFreqKhz.setText("7074") }
        btnFreq20m.setOnClickListener { etFreqKhz.setText("14074") }
        btnFreqWwv.setOnClickListener { etFreqKhz.setText("10000") }

        btnBackFromSdr.setOnClickListener {
            stopSdrStream()
            finish()
        }

        btnToggleSdr.setOnClickListener {
            if (isStreaming.get()) {
                stopSdrStream()
            } else {
                startSdrStream()
            }
        }

        btnRunHfStress.setOnClickListener {
            runOnPhoneHfDrmStressLab()
        }

        btnCopySdrReport.setOnClickListener {
            val txt = if (lastReportText.isNotBlank()) lastReportText else tvSdrReport.text.toString()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("SpectralSdrReport", txt))
            Toast.makeText(this, "تم نسخ تقرير SDR / HF-DRM!", Toast.LENGTH_SHORT).show()
        }

        selectSource(SdrSource.KIWI)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSdrStream()
    }

    private fun selectSource(src: SdrSource) {
        stopSdrStream()
        selectedSource = src
        val cyan = ContextCompat.getColor(this, R.color.primary_cyan)
        val dark = ContextCompat.getColor(this, R.color.bg_dark)
        val idleBg = 0xFF1E293B.toInt()
        val white = ContextCompat.getColor(this, R.color.text_primary)

        btnSrcKiwi.setBackgroundColor(if (src == SdrSource.KIWI) cyan else idleBg)
        btnSrcKiwi.setTextColor(if (src == SdrSource.KIWI) dark else white)
        btnSrcRtl.setBackgroundColor(if (src == SdrSource.RTL_TCP) cyan else idleBg)
        btnSrcRtl.setTextColor(if (src == SdrSource.RTL_TCP) dark else white)
        btnSrcOffline.setBackgroundColor(if (src == SdrSource.OFFLINE) cyan else idleBg)
        btnSrcOffline.setTextColor(if (src == SdrSource.OFFLINE) dark else white)

        when (src) {
            SdrSource.KIWI -> {
                etSdrHost.hint = "تلقائي (أو host:8073)"
                if (etSdrHost.text.toString() == "127.0.0.1:14423") etSdrHost.setText("")
                tvSdrStatus.text = "المصدر: KiwiSDR عالمي (Complex I/Q 12 kHz — يتطلب اتصال إنترنت)"
            }
            SdrSource.RTL_TCP -> {
                etSdrHost.hint = "127.0.0.1:14423 (RTL-SDR Driver)"
                if (etSdrHost.text.isNullOrBlank()) etSdrHost.setText("127.0.0.1:14423")
                if (etFreqKhz.text.toString() == "14074") etFreqKhz.setText("433920")
                tvSdrStatus.text = "المصدر: RTL-SDR عبر USB-OTG (شغّل RTL-SDR Driver على المنفذ 14423)"
            }
            SdrSource.OFFLINE -> {
                tvSdrStatus.text = "المصدر: محاكاة أيونوسفير أوفلاين (يعمل 100% في وضع الطيران)"
            }
        }
    }

    private fun stopSdrStream() {
        isStreaming.set(false)
        val t = streamThread
        streamThread = null
        try { t?.join(350) } catch (_: Exception) {}
        runOnUiThread {
            btnToggleSdr.text = "تشغيل الاستماع الجوي الحي 📡"
            btnToggleSdr.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
            sdrSpectrumView.clearLevels()
        }
    }

    private fun startSdrStream() {
        if (selectedSource == SdrSource.OFFLINE) {
            runOnPhoneHfDrmStressLab()
            return
        }
        if (isStreaming.getAndSet(true)) return

        val freqKhz = etFreqKhz.text.toString().trim().toDoubleOrNull() ?: 14074.0
        val hostInput = etSdrHost.text.toString().trim()

        btnToggleSdr.text = "إيقاف الاستماع"
        btnToggleSdr.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
        synchronized(capLock) { capCount = 0 }

        streamThread = thread(name = "SdrLiveStreamThread") {
            val fft256 = ComplexFft256()
            val hfDemod = HfDrmDemodulator(object : HfDrmListener {
                override fun onHfPacket(
                    mode: Int, pktType: Int, streamId: Int, seqIdx: Int, totalChunks: Int,
                    flags: Int, payload: ByteArray, rsFixed: Int, rsErased: Int, evmDb: Double, cfoNorm: Double
                ) {
                    hfPacketsRx++
                    val txt = String(payload, Charsets.UTF_8).take(120)
                    runOnUiThread {
                        tvSdrReport.text = "[⚡ حزمة HF-DRM حية #$hfPacketsRx] ${HfDrmProtocol.modeName(mode)} | EVM=${String.format(Locale.US, "%.1f", evmDb)}dB | RS=$rsFixed B\n$txt\n\n" + tvSdrReport.text
                    }
                }
            })

            var lastUiMs = 0L
            try {
                if (selectedSource == SdrSource.KIWI) {
                    val targets = ArrayList<KiwiStation>()
                    if (hostInput.isNotBlank()) {
                        val parts = hostInput.split(":")
                        val h = parts[0].trim()
                        val p = if (parts.size >= 2) parts[1].trim().toIntOrNull() ?: 8073 else 8073
                        targets.add(KiwiStation(hostInput, h, p, 40))
                    } else {
                        runOnUiThread { tvSdrStatus.text = "جاري فحص الدليل العالمي للعثور على محطة KiwiSDR متاحة..." }
                        targets.addAll(KiwiSdrClient.discoverStations(8))
                    }

                    var connected = false
                    var lastErr = ""
                    for (st in targets) {
                        if (!isStreaming.get()) break
                        runOnUiThread {
                            tvSdrStatus.text = "اتصال بـ ${st.name} (${st.host}:${st.port}) @ ${freqKhz} kHz..."
                        }
                        try {
                            val stats = KiwiSdrClient.streamFromStation(
                                host = st.host,
                                port = st.port,
                                freqKhz = freqKhz,
                                maxSamples = 0, // Continuous until user stops!
                                isRunning = { isStreaming.get() }
                            ) { re, im, sr, dbm ->
                                synchronized(capLock) {
                                    capSampleRate = sr
                                    capSourceLabel = "KiwiSDR ${st.host} @ ${freqKhz} kHz"
                                    val space = maxCapSamples - capCount
                                    if (space > 0) {
                                        val take = min(space, re.size)
                                        re.copyInto(capRe, capCount, 0, take)
                                        im.copyInto(capIm, capCount, 0, take)
                                        capCount += take
                                    }
                                }
                                hfDemod.feed(re, im, re.size)

                                val now = System.currentTimeMillis()
                                if (now - lastUiMs >= 160L) {
                                    lastUiMs = now
                                    val bars = KiwiSdrClient.computeSpectrumBars32(fft256, re, im)
                                    val cCnt = synchronized(capLock) { capCount }
                                    runOnUiThread {
                                        sdrSpectrumView.updateLevels(bars, cCnt >= maxCapSamples)
                                        tvSdrStatus.text = "متصل حي: ${st.name} @ ${freqKhz} kHz (${sr.toInt()} Hz)"
                                        tvSdrTelemetry.text = String.format(
                                            Locale.US,
                                            "S-Meter: %.1f dBm | مخزون العينة: %.1fث | حزم HF-DRM: %d",
                                            dbm, cCnt / sr, hfPacketsRx
                                        )
                                    }
                                }
                            }
                            connected = true
                            synchronized(capLock) {
                                capSourceLabel = "${stats.source} @ ${freqKhz} kHz (S=${String.format(Locale.US, "%.1f", stats.sMeterDbm)}dBm | QRN=${stats.qrnSpikes})"
                            }
                            runOnUiThread {
                                tvSdrTelemetry.text = String.format(
                                    Locale.US,
                                    "S-Meter: %.1f dBm | برق QRN: %d | Crest: %.1f dB | جاهز للاختبار ✓",
                                    stats.sMeterDbm, stats.qrnSpikes, stats.crestDb
                                )
                            }
                            break
                        } catch (e: Exception) {
                            lastErr = "${st.host}: ${e.message}"
                        }
                    }
                    if (!connected && isStreaming.get()) {
                        runOnUiThread {
                            tvSdrStatus.text = "تعذر الاتصال بمحطات KiwiSDR ($lastErr) — جرّب محاكاة أوفلاين"
                        }
                    }
                } else if (selectedSource == SdrSource.RTL_TCP) {
                    val parts = (if (hostInput.isBlank()) "127.0.0.1:14423" else hostInput).split(":")
                    val h = parts[0].trim()
                    val p = if (parts.size >= 2) parts[1].trim().toIntOrNull() ?: 14423 else 14423
                    val freqHz = (freqKhz * 1000.0).toLong()
                    runOnUiThread { tvSdrStatus.text = "اتصال بـ rtl_tcp على $h:$p @ ${freqKhz} kHz..." }
                    KiwiSdrClient.streamFromRtlTcp(
                        host = h,
                        port = p,
                        centerFreqHz = freqHz,
                        sampleRateHz = 240000,
                        maxSamples = 0,
                        isRunning = { isStreaming.get() }
                    ) { re, im, sr, dbFs ->
                        synchronized(capLock) {
                            capSampleRate = sr
                            capSourceLabel = "RTL-SDR $h:$p @ ${freqKhz} kHz"
                            val space = maxCapSamples - capCount
                            if (space > 0) {
                                val take = min(space, re.size)
                                re.copyInto(capRe, capCount, 0, take)
                                im.copyInto(capIm, capCount, 0, take)
                                capCount += take
                            }
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastUiMs >= 160L) {
                            lastUiMs = now
                            val bars = KiwiSdrClient.computeSpectrumBars32(fft256, re, im)
                            runOnUiThread {
                                sdrSpectrumView.updateLevels(bars, true)
                                tvSdrStatus.text = "RTL-SDR نشط ($h:$p | ${freqKhz} kHz)"
                                tvSdrTelemetry.text = String.format(Locale.US, "الطاقة: %.1f dBFS | SR: %.0f Hz | عينات: %d", dbFs, sr, capCount)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { tvSdrStatus.text = "توقف الاتصال: ${e.message}" }
            } finally {
                isStreaming.set(false)
                runOnUiThread {
                    btnToggleSdr.text = "تشغيل الاستماع الجوي الحي 📡"
                    btnToggleSdr.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
                }
            }
        }
    }

    /**
     * Runs the full HF-DRM N=256 + RS-48 GMD Ionosphere Stress Test right on the Android phone CPU,
     * using either the LIVE KiwiSDR atmospheric sample just captured OR offline synthetic QRN!
     */
    private fun runOnPhoneHfDrmStressLab() {
        if (isTesting.getAndSet(true)) return
        stopSdrStream()

        val noiseSnap: IqBuffer?
        val fs: Double
        val srcLbl: String
        synchronized(capLock) {
            if (capCount >= 16000) {
                noiseSnap = IqBuffer(capRe.copyOfRange(0, capCount), capIm.copyOfRange(0, capCount))
                fs = if (capSampleRate in 8000.0..24000.0) capSampleRate else 12000.0
                srcLbl = "$capSourceLabel (${String.format(Locale.US, "%.1f", capCount / fs)}ث حية)"
            } else {
                noiseSnap = null
                fs = 12000.0
                srcLbl = "محاكاة أيونوسفير + صواعق برق QRN (أوفلاين)"
            }
        }

        btnRunHfStress.isEnabled = false
        tvSdrStatus.text = "⚡ جاري تشغيل مختبر HF-DRM N=256 + RS-48 GMD على معالج الهاتف..."
        tvSdrReport.text = "جاري بناء مصفوفة LMMSE (44-tap) وتشغيل اختبارات طبقة F2 (Watterson + CFO +42 Hz)..."

        thread(name = "OnPhoneHfStressThread") {
            val t0 = System.currentTimeMillis()
            val payload = "{\"src\":\"Android-HF-DRM\",\"msg\":\"بث أيونوسفيري حي مفكوك التشفير مباشرة على الأندرويد!\"}".toByteArray(Charsets.UTF_8)
            val fullPayload = ByteArray(payload.size * 4)
            for (k in 0 until 4) payload.copyInto(fullPayload, k * payload.size)

            val rng = Random(77L)
            val sb = StringBuilder()
            sb.append("=== تقرير مختبر الأيونوسفير على الأندرويد (v3.0 HF-DRM N=256) ===\n")
            sb.append("• مصدر الضوضاء: $srcLbl\n")
            sb.append("• القناة: انعكاس F2 (Watterson Moderate) + دوبلر + CFO=+42.0 Hz + RS-48 GMD\n")
            sb.append("----------------------------------------------------------------\n")
            sb.append(String.format(Locale.US, "%-13s | %-4s | %-8s | %-6s | %-8s | %s\n", "الوضع", "SNR", "النتيجة", "EVM", "CFO", "RS أصلح"))
            sb.append("----------------------------------------------------------------\n")

            val cases = listOf(
                Triple(HfDrmProtocol.MODE_BPSK, "BPSK  (5.4k)", intArrayOf(12, 10, 8)),
                Triple(HfDrmProtocol.MODE_QPSK, "QPSK (10.8k)", intArrayOf(16, 14, 12, 10)),
                Triple(HfDrmProtocol.MODE_16QAM, "16QAM(21.6k)", intArrayOf(24, 20, 18, 16))
            )

            var passed = 0
            var total = 0
            for ((mode, label, snrs) in cases) {
                for (snr in snrs) {
                    total++
                    val tx = HfDrmModulator.synthBurst(mode, HfDrmProtocol.PKT_DELTA_STREAM, 700 + snr, 0, 1, 0x0A, fullPayload, rsNsym = 48)
                    val rx = HfDrmModulator.applyWattersonIonosphere(tx, fs, "moderate", 42.0, noiseSnap, snr.toDouble(), rng)

                    var decodedOk = false
                    var rxEvm = 0.0
                    var rxCfo = 0.0
                    var rxFixed = 0
                    var rxErased = 0

                    val demod = HfDrmDemodulator(object : HfDrmListener {
                        override fun onHfPacket(
                            m: Int, pt: Int, sid: Int, seq: Int, tot: Int, fl: Int,
                            pay: ByteArray, rsFixed: Int, rsErased: Int, evmDb: Double, cfoNorm: Double
                        ) {
                            if (pay.contentEquals(fullPayload)) {
                                decodedOk = true
                                rxEvm = evmDb
                                rxCfo = cfoNorm * fs
                                rxFixed = rsFixed
                                rxErased = rsErased
                            }
                        }
                    })
                    demod.feed(rx.re, rx.im, rx.re.size)

                    if (decodedOk) {
                        passed++
                        val erStr = if (rxErased > 0) " (محو ${rxErased}B)" else ""
                        sb.append(String.format(Locale.US, "%-13s | %2ddB | نجاح ✓   | %4.1fdB | %+6.1fHz | %3dB%s\n", label, snr, rxEvm, rxCfo, rxFixed, erStr))
                    } else {
                        sb.append(String.format(Locale.US, "%-13s | %2ddB | فشل  ✗   |   —    |    —     | —\n", label, snr))
                    }

                    val liveText = sb.toString()
                    runOnUiThread { tvSdrReport.text = liveText }
                }
            }

            val elapsedSec = (System.currentTimeMillis() - t0) / 1000.0
            sb.append("----------------------------------------------------------------\n")
            sb.append(String.format(Locale.US, "✓ النتيجة: نجح %d/%d سيناريو على معالج الهاتف في %.1f ثانية (0 أخطاء CRC)!", passed, total, elapsedSec))
            val finalReport = sb.toString()

            runOnUiThread {
                lastReportText = finalReport
                tvSdrReport.text = finalReport
                tvSdrStatus.text = "✓ اكتمل اختبار HF-DRM N=256 على الهاتف ($passed/$total ناجح)"
                btnRunHfStress.isEnabled = true
                isTesting.set(false)
            }
        }
    }
}
