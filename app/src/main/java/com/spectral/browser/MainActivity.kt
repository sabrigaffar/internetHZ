package com.spectral.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var etFreq: EditText
    private lateinit var btnTune: Button
    private lateinit var btnRoot: Button
    private lateinit var btnToggleListen: Button
    private lateinit var tvRxInfo: TextView
    private lateinit var tvTxInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSignalLabel: TextView
    private lateinit var pbSignal: ProgressBar
    private lateinit var tvListHeader: TextView
    private lateinit var tvEmptyHint: TextView
    private lateinit var itemsContainer: LinearLayout
    private lateinit var tvFileHeader: TextView
    private lateinit var tvFileContent: TextView
    private lateinit var tvLog: TextView

    @Volatile
    private var currentFreq: Int = SpectralProtocol.ROOT_FREQ
    @Volatile
    private var demodulator: ChannelDemodulator? = null

    private val isListening = AtomicBoolean(false)
    private val isTransmitting = AtomicBoolean(false)
    private var rxThread: Thread? = null
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    companion object {
        private const val REQ_AUDIO_PERMISSION = 101
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etFreq = findViewById(R.id.etFreq)
        btnTune = findViewById(R.id.btnTune)
        btnRoot = findViewById(R.id.btnRoot)
        btnToggleListen = findViewById(R.id.btnToggleListen)
        tvRxInfo = findViewById(R.id.tvRxInfo)
        tvTxInfo = findViewById(R.id.tvTxInfo)
        tvStatus = findViewById(R.id.tvStatus)
        tvSignalLabel = findViewById(R.id.tvSignalLabel)
        pbSignal = findViewById(R.id.pbSignal)
        tvListHeader = findViewById(R.id.tvListHeader)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        itemsContainer = findViewById(R.id.itemsContainer)
        tvFileHeader = findViewById(R.id.tvFileHeader)
        tvFileContent = findViewById(R.id.tvFileContent)
        tvLog = findViewById(R.id.tvLog)

        tuneToFrequency(SpectralProtocol.ROOT_FREQ)

        btnTune.setOnClickListener {
            val f = etFreq.text.toString().trim().toIntOrNull()
            if (f == null || f < 400 || f > 6000) {
                Toast.makeText(this, "أدخل تردداً صحيحاً بين 400 و 6000 Hz", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            tuneToFrequency(f)
        }

        btnRoot.setOnClickListener {
            tuneToFrequency(SpectralProtocol.ROOT_FREQ)
        }

        btnToggleListen.setOnClickListener {
            if (isListening.get()) {
                stopListening()
            } else {
                checkPermissionAndStart()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopListening()
    }

    private fun tuneToFrequency(freq: Int) {
        currentFreq = freq
        etFreq.setText(freq.toString())
        val txFreq = freq + SpectralProtocol.DUPLEX_OFFSET
        tvRxInfo.text = "استقبال RX: $freq Hz"
        tvTxInfo.text = "طلب TX: $txFreq Hz (+${SpectralProtocol.DUPLEX_OFFSET})"
        tvListHeader.text = if (freq == SpectralProtocol.ROOT_FREQ) {
            "فهرس القرص الجذري C: ($freq Hz)"
        } else {
            "محتوى القناة ($freq Hz)"
        }
        itemsContainer.removeAllViews()
        tvEmptyHint.visibility = View.VISIBLE
        tvEmptyHint.text = "جاري انتظار بث التردد $freq Hz (حوالي 10-15 ثانية)..."

        demodulator = createDemodulator(freq.toDouble())
        appendLog("ضبط المستقبل على $freq Hz (حارة الطلب: $txFreq Hz)")
    }

    private fun createDemodulator(freq: Double): ChannelDemodulator {
        return ChannelDemodulator(
            centerFreq = freq,
            minAmp = 0.0005,
            onPacket = { rxFreq, pktType, payload ->
                val text = String(payload, Charsets.UTF_8)
                runOnUiThread {
                    handleIncomingPacket(rxFreq.toInt(), pktType, text)
                }
            },
            onTelemetry = { amp, stateText ->
                val pct = min(100, (amp * 900.0).toInt())
                runOnUiThread {
                    if (isListening.get()) {
                        pbSignal.progress = pct
                        tvSignalLabel.text = "قوة إشارة القناة ($currentFreq Hz): $pct%"
                        if (!isTransmitting.get()) {
                            tvStatus.text = "الحالة: $stateText"
                        }
                    }
                }
            }
        )
    }

    private fun handleIncomingPacket(freq: Int, pktType: Int, text: String) {
        if (freq != currentFreq) return
        appendLog("RX [$freq Hz] نوع=0x${pktType.toString(16)} -> $text")

        when (pktType) {
            SpectralProtocol.TYPE_INDEX -> renderIndexItems(text)
            SpectralProtocol.TYPE_FILE -> {
                val sep = text.indexOf("::")
                if (sep > 0) {
                    val fname = text.substring(0, sep)
                    val content = text.substring(sep + 2)
                    tvFileHeader.text = "الملف المستلم: $fname (عبر $freq Hz)"
                    tvFileContent.text = content
                } else {
                    tvFileHeader.text = "بيانات مستلمة ($freq Hz)"
                    tvFileContent.text = text
                }
                Toast.makeText(this, "تم استلام محتوى الملف بنجاح!", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderIndexItems(raw: String) {
        itemsContainer.removeAllViews()
        if (raw.isBlank() || raw == "EMPTY") {
            tvEmptyHint.visibility = View.VISIBLE
            tvEmptyHint.text = "القناة فارغة حالياً."
            return
        }
        tvEmptyHint.visibility = View.GONE

        val entries = raw.split("|")
        for (entry in entries) {
            val parts = entry.split(":", limit = 2)
            if (parts.size < 2) continue
            val key = parts[0].trim()
            val label = parts[1].trim()
            val keyNum = key.toIntOrNull()

            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 15f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundColor(0xFF1E293B.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 8, 0, 0)
                layoutParams = lp
                setPadding(24, 20, 24, 20)

                if (keyNum != null && keyNum >= 500) {
                    // مجلد له تردد فرعي (مثل 1200:1_Docs)
                    text = "📁  $label   —   افتح التردد $keyNum Hz"
                    setOnClickListener {
                        tuneToFrequency(keyNum)
                    }
                } else {
                    // ملف داخل المجلد الحالي (مثل 1:plan.txt)
                    val txFreq = currentFreq + SpectralProtocol.DUPLEX_OFFSET
                    text = "📄  [$key] $label   —   اضغط للطلب ($txFreq Hz)"
                    setOnClickListener {
                        sendFileRequest(key, label)
                    }
                }
            }
            itemsContainer.addView(btn)
        }
    }

    private fun sendFileRequest(fileId: String, fileName: String) {
        if (isTransmitting.get()) {
            Toast.makeText(this, "جاري إرسال طلب آخر حالياً...", Toast.LENGTH_SHORT).show()
            return
        }
        val txFreq = currentFreq + SpectralProtocol.DUPLEX_OFFSET
        isTransmitting.set(true)
        tvStatus.text = "جاري بث طلب '$fileName' على $txFreq Hz بالتوازي..."
        appendLog("TX [$txFreq Hz] إرسال طلب الملف رقم '$fileId' ($fileName)...")

        thread(name = "SpectralTxThread") {
            var track: AudioTrack? = null
            try {
                val pcm = SpectralProtocol.synthesizePacketPcm(
                    centerFreq = txFreq.toDouble(),
                    pktType = SpectralProtocol.TYPE_REQ_FILE,
                    payload = fileId.toByteArray(Charsets.UTF_8),
                    repeats = 2,
                    amplitude = 0.85
                )

                val minBuf = AudioTrack.getMinBufferSize(
                    SpectralProtocol.SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = maxOf(minBuf, pcm.size * 2)

                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SpectralProtocol.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()

                val durationMs = (pcm.size * 1000L) / SpectralProtocol.SAMPLE_RATE + 150L
                Thread.sleep(durationMs)
            } catch (e: Exception) {
                runOnUiThread {
                    appendLog("خطأ أثناء البث: ${e.message}")
                }
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
                isTransmitting.set(false)
                runOnUiThread {
                    appendLog("انتهى بث الطلب على $txFreq Hz — بانتظار رد السيرفر على $currentFreq Hz")
                    if (isListening.get()) {
                        tvStatus.text = "الحالة: بانتظار وصول الملف على $currentFreq Hz..."
                    }
                }
            }
        }
    }

    private fun checkPermissionAndStart() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!granted) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERMISSION
            )
            return
        }
        startListening()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PERMISSION) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startListening()
            } else {
                Toast.makeText(this, "إذن الميكروفون مطلوب لاستقبال الترددات", Toast.LENGTH_LONG).show()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startListening() {
        if (isListening.getAndSet(true)) return

        btnToggleListen.text = "إيقاف الاستماع"
        btnToggleListen.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
        tvStatus.text = "الحالة: فتح الميكروفون الخام..."

        demodulator = createDemodulator(currentFreq.toDouble())

        rxThread = thread(name = "SpectralRxThread") {
            val minBuf = AudioRecord.getMinBufferSize(
                SpectralProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = maxOf(minBuf * 2, 8192)

            // محاولة فتح الصوت الخام UNPROCESSED أولاً لتجنب فلاتر الضجيج
            val sources = listOf(
                MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED (خام)",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )

            var recorder: AudioRecord? = null
            var chosenName = ""
            for ((src, name) in sources) {
                try {
                    val rec = AudioRecord(
                        src,
                        SpectralProtocol.SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes
                    )
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        recorder = rec
                        chosenName = name
                        break
                    } else {
                        rec.release()
                    }
                } catch (_: Exception) {
                }
            }

            if (recorder == null) {
                isListening.set(false)
                runOnUiThread {
                    appendLog("فشل تهيئة الميكروفون على هذا الجهاز.")
                    stopListening()
                }
                return@thread
            }

            runOnUiThread {
                appendLog("تم تشغيل الميكروفون بنجاح: $chosenName")
                tvStatus.text = "الحالة: جاري مسح التردد $currentFreq Hz..."
            }

            val chunk = ShortArray(2048)
            try {
                recorder.startRecording()
                while (isListening.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        demodulator?.feed(chunk, read)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { appendLog("توقف الاستقبال: ${e.message}") }
            } finally {
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopListening() {
        isListening.set(false)
        rxThread = null
        btnToggleListen.text = "ابدأ الاستماع"
        btnToggleListen.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
        tvStatus.text = "الحالة: متوقف"
        pbSignal.progress = 0
        tvSignalLabel.text = "قوة إشارة القناة: 0%"
    }

    private fun appendLog(msg: String) {
        val ts = timeFmt.format(Date())
        logLines.addFirst("[$ts] $msg")
        while (logLines.size > 14) logLines.removeLast()
        tvLog.text = logLines.joinToString("\n")
    }
}
