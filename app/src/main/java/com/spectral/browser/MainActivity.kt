package com.spectral.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

data class SavedSpectralFile(
    val fileName: String,
    val freqHz: Int,
    val content: String,
    val sizeBytes: Int,
    val crcHex: String,
    val savedLocation: String,
    val receivedAt: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var etFreq: EditText
    private lateinit var btnTune: Button
    private lateinit var btnRoot: Button
    private lateinit var btnToggleListen: Button
    private lateinit var btnClearLog: Button
    private lateinit var tvRxInfo: TextView
    private lateinit var tvTxInfo: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvSignalLabel: TextView
    private lateinit var pbSignal: ProgressBar
    private lateinit var tvPacketProgress: TextView
    private lateinit var pbPacket: ProgressBar
    private lateinit var tvStats: TextView
    private lateinit var tvListHeader: TextView
    private lateinit var tvEmptyHint: TextView
    private lateinit var itemsContainer: LinearLayout
    private lateinit var tvFileHeader: TextView
    private lateinit var tvSavedPath: TextView
    private lateinit var tvFileContent: TextView
    private lateinit var tvCacheHeader: TextView
    private lateinit var tvCacheEmpty: TextView
    private lateinit var cacheContainer: LinearLayout
    private lateinit var tvLog: TextView

    @Volatile
    private var currentFreq: Int = SpectralProtocol.ROOT_FREQ
    @Volatile
    private var demodulator: ChannelDemodulator? = null

    private val isListening = AtomicBoolean(false)
    private val isTransmitting = AtomicBoolean(false)
    private var rxThread: Thread? = null

    private val logLines = ArrayDeque<String>()
    private val savedFiles = LinkedHashMap<String, SavedSpectralFile>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var okPacketsCount = 0
    private var crcErrorsCount = 0

    companion object {
        private const val REQ_AUDIO_PERMISSION = 101
        private const val SUBFOLDER_NAME = "SpectralInternet"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etFreq = findViewById(R.id.etFreq)
        btnTune = findViewById(R.id.btnTune)
        btnRoot = findViewById(R.id.btnRoot)
        btnToggleListen = findViewById(R.id.btnToggleListen)
        btnClearLog = findViewById(R.id.btnClearLog)
        tvRxInfo = findViewById(R.id.tvRxInfo)
        tvTxInfo = findViewById(R.id.tvTxInfo)
        tvStatus = findViewById(R.id.tvStatus)
        tvSignalLabel = findViewById(R.id.tvSignalLabel)
        pbSignal = findViewById(R.id.pbSignal)
        tvPacketProgress = findViewById(R.id.tvPacketProgress)
        pbPacket = findViewById(R.id.pbPacket)
        tvStats = findViewById(R.id.tvStats)
        tvListHeader = findViewById(R.id.tvListHeader)
        tvEmptyHint = findViewById(R.id.tvEmptyHint)
        itemsContainer = findViewById(R.id.itemsContainer)
        tvFileHeader = findViewById(R.id.tvFileHeader)
        tvSavedPath = findViewById(R.id.tvSavedPath)
        tvFileContent = findViewById(R.id.tvFileContent)
        tvCacheHeader = findViewById(R.id.tvCacheHeader)
        tvCacheEmpty = findViewById(R.id.tvCacheEmpty)
        cacheContainer = findViewById(R.id.cacheContainer)
        tvLog = findViewById(R.id.tvLog)

        tuneToFrequency(SpectralProtocol.ROOT_FREQ)
        updateStatsView()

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

        btnClearLog.setOnClickListener {
            logLines.clear()
            tvLog.text = ""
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
        tvEmptyHint.text = "جاري انتظار بث التردد $freq Hz (حوالي 6-15 ثانية)..."
        pbPacket.progress = 0
        tvPacketProgress.text = "تقدم الحزمة الجارية: بانتظار قفل التزامن (SYNC) على $freq Hz..."

        demodulator = createDemodulator(freq.toDouble())
        appendLog("[TUNE] ضبط المستقبل على $freq Hz (حارة الطلب: $txFreq Hz)")
    }

    private fun createDemodulator(freq: Double): ChannelDemodulator {
        return ChannelDemodulator(
            centerFreq = freq,
            minAmp = 0.0005,
            listener = object : DemodListener {
                override fun onSyncLocked(freq: Double, corr: Double, avgAmp: Double) {
                    val fInt = freq.toInt()
                    val corrPct = (corr * 100.0).toInt().coerceIn(0, 100)
                    runOnUiThread {
                        if (fInt != currentFreq) return@runOnUiThread
                        appendLog("[SYNC] قفل التزامن على $fInt Hz | تطابق $corrPct%")
                        tvPacketProgress.text = "2/4 تم قفل التزامن ($corrPct%) — قراءة ترويسة الحزمة..."
                        pbPacket.progress = 5
                    }
                }

                override fun onHeaderDecoded(freq: Double, pktType: Int, pktLen: Int) {
                    val fInt = freq.toInt()
                    val estSec = ((pktLen + 1) * 8.0 * SpectralProtocol.BIT_SAMPLES) / SpectralProtocol.SAMPLE_RATE
                    val estText = String.format(Locale.US, "%.1f", estSec)
                    val typeName = SpectralProtocol.typeLabel(pktType)
                    runOnUiThread {
                        if (fInt != currentFreq) return@runOnUiThread
                        appendLog("[HDR ] $fInt Hz | نوع: $typeName | الحجم: $pktLen بايت (~${estText}ث)")
                        tvPacketProgress.text = "4/4 جاري استلام $typeName: 0 / $pktLen بايت (0%)"
                        pbPacket.progress = 8
                    }
                }

                override fun onProgress(
                    freq: Double,
                    pktType: Int,
                    bytesReceived: Int,
                    totalBytes: Int,
                    stageLabel: String,
                    peakAmp: Double
                ) {
                    val fInt = freq.toInt()
                    val db = 20.0 * log10(max(peakAmp, 1e-6))
                    val sigPct = (((db + 66.0) / 50.0) * 100.0).toInt().coerceIn(0, 100)
                    val dbInt = db.toInt()

                    runOnUiThread {
                        if (!isListening.get() || fInt != currentFreq) return@runOnUiThread
                        pbSignal.progress = sigPct
                        tvSignalLabel.text = "قوة إشارة القناة ($currentFreq Hz): $sigPct% ($dbInt dB)"
                        if (!isTransmitting.get()) {
                            tvStatus.text = "الحالة: $stageLabel"
                        }
                        if (totalBytes > 0) {
                            val pct = ((bytesReceived * 100) / max(1, totalBytes)).coerceIn(0, 100)
                            pbPacket.progress = pct
                            val typeName = SpectralProtocol.typeLabel(pktType)
                            tvPacketProgress.text = "4/4 استلام $typeName: $bytesReceived / $totalBytes بايت ($pct%)"
                        } else if (stageLabel.startsWith("1/4")) {
                            pbPacket.progress = 0
                            tvPacketProgress.text = "تقدم الحزمة الجارية: بانتظار قفل التزامن (SYNC)..."
                        }
                    }
                }

                override fun onPacket(freq: Double, pktType: Int, payload: ByteArray, crcByte: Int) {
                    val fInt = freq.toInt()
                    val text = String(payload, Charsets.UTF_8)
                    val crcHex = String.format(Locale.US, "0x%02X", crcByte)
                    runOnUiThread {
                        handleIncomingPacket(fInt, pktType, text, payload.size, crcHex)
                    }
                }

                override fun onCrcError(freq: Double, pktType: Int, pktLen: Int, expectedCrc: Int, actualCrc: Int) {
                    val fInt = freq.toInt()
                    val expHex = String.format(Locale.US, "0x%02X", expectedCrc)
                    val actHex = String.format(Locale.US, "0x%02X", actualCrc)
                    runOnUiThread {
                        if (fInt != currentFreq) return@runOnUiThread
                        crcErrorsCount++
                        updateStatsView()
                        pbPacket.progress = 0
                        tvPacketProgress.text = "فشل تحقق CRC (تشويش لحظي) — إعادة انتظار التزامن..."
                        appendLog("[CRC✗] $fInt Hz | ${SpectralProtocol.typeLabel(pktType)} ($pktLen بايت) | متوقع=$expHex وصل=$actHex")
                    }
                }
            }
        )
    }

    private fun handleIncomingPacket(freq: Int, pktType: Int, text: String, sizeBytes: Int, crcHex: String) {
        if (freq != currentFreq) return
        okPacketsCount++
        pbPacket.progress = 100

        when (pktType) {
            SpectralProtocol.TYPE_INDEX -> {
                tvPacketProgress.text = "✓ اكتمل استلام الفهرس ($sizeBytes بايت | CRC=$crcHex)"
                appendLog("[OK ✓] فهرس ($freq Hz | $sizeBytes بايت | CRC=$crcHex) -> $text")
                renderIndexItems(text)
            }
            SpectralProtocol.TYPE_FILE -> {
                val sep = text.indexOf("::")
                val rawName = if (sep > 0) text.substring(0, sep).trim() else "file_${freq}Hz.txt"
                val content = if (sep > 0) text.substring(sep + 2) else text
                val safeName = sanitizeFileName(rawName)
                val cacheKey = "${freq}_$safeName"

                val existing = savedFiles[cacheKey]
                val isNewOrChanged = (existing == null || existing.content != content)
                val savedPath = if (isNewOrChanged) {
                    saveFileToPhoneStorage(safeName, content)
                } else {
                    existing!!.savedLocation
                }

                val record = SavedSpectralFile(
                    fileName = safeName,
                    freqHz = freq,
                    content = content,
                    sizeBytes = sizeBytes,
                    crcHex = crcHex,
                    savedLocation = savedPath,
                    receivedAt = timeFmt.format(Date())
                )
                savedFiles[cacheKey] = record

                tvPacketProgress.text = "✓ اكتمل استلام الملف '$safeName' ($sizeBytes بايت | CRC=$crcHex)"
                displayFile(record)
                renderSavedCacheList()

                if (isNewOrChanged) {
                    appendLog("[SAVE] استلام وحفظ '$safeName' ($sizeBytes بايت | CRC=$crcHex) -> $savedPath")
                    Toast.makeText(this, "تم استلام وحفظ $safeName في التنزيلات!", Toast.LENGTH_SHORT).show()
                } else {
                    appendLog("[SYNC✓] تأكيد بث '$safeName' ($sizeBytes بايت | CRC=$crcHex) — محفوظ مسبقاً")
                }
            }
        }
        updateStatsView()
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
        return if (cleaned.isBlank()) "received_file.txt" else cleaned
    }

    /**
     * يحفظ الملف المستلم فعلياً على ذاكرة الهاتف في:
     * Downloads/SpectralInternet/<fileName> (لأندرويد 10+) أو مجلد التطبيق الخارجي (لأندرويد الأقدم).
     */
    private fun saveFileToPhoneStorage(fileName: String, content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER_NAME/"
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

                // التحقق من وجود ملف بنفس الاسم لتحديثه بدل إنشاء نسخ مكررة
                var existingUri = run {
                    val projection = arrayOf(MediaStore.Downloads._ID)
                    val selection = "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?"
                    val args = arrayOf(fileName, relPath)
                    contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val id = cursor.getLong(0)
                            ContentUris.withAppendedId(collection, id)
                        } else null
                    }
                }

                if (existingUri == null) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    }
                    existingUri = contentResolver.insert(collection, values)
                }

                if (existingUri != null) {
                    contentResolver.openOutputStream(existingUri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    return "Downloads/$SUBFOLDER_NAME/$fileName"
                }
            } catch (e: Exception) {
                appendLog("[WARN] تعذر الحفظ في Downloads العامة (${e.message}) — استخدام التخزين المحلي")
            }
        }

        // مسار بديل مضمون دائماً بدون أذونات إضافية
        return try {
            val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val folder = File(baseDir, SUBFOLDER_NAME)
            if (!folder.exists()) folder.mkdirs()
            val outFile = File(folder, fileName)
            outFile.writeBytes(bytes)
            outFile.absolutePath
        } catch (e: Exception) {
            "ذاكرة مؤقتة فقط (خطأ حفظ: ${e.message})"
        }
    }

    private fun displayFile(record: SavedSpectralFile) {
        tvFileHeader.text = "الملف المستلم: ${record.fileName} (${record.freqHz} Hz | ${record.sizeBytes} بايت)"
        tvSavedPath.text = "محفوظ فعلياً في: ${record.savedLocation}  [التحقق CRC=${record.crcHex}]"
        tvFileContent.text = record.content
    }

    private fun renderSavedCacheList() {
        tvCacheHeader.text = "الملفات المحفوظة على الهاتف (${savedFiles.size})"
        cacheContainer.removeAllViews()
        if (savedFiles.isEmpty()) {
            tvCacheEmpty.visibility = View.VISIBLE
            return
        }
        tvCacheEmpty.visibility = View.GONE

        for (record in savedFiles.values.reversed()) {
            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundColor(0xFF17253B.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 8, 0, 0)
                layoutParams = lp
                setPadding(20, 16, 20, 16)
                text = "💾  ${record.fileName}  (${record.freqHz} Hz | ${record.sizeBytes}B | ${record.receivedAt})"
                setOnClickListener {
                    displayFile(record)
                    Toast.makeText(context, "عرض النسخة المحفوظة من ${record.fileName}", Toast.LENGTH_SHORT).show()
                }
            }
            cacheContainer.addView(btn)
        }
    }

    private fun updateStatsView() {
        tvStats.text = "الإحصاءات: حزم سليمة: $okPacketsCount | أخطاء CRC: $crcErrorsCount | ملفات محفوظة: ${savedFiles.size}"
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
                    text = "📁  $label   —   افتح التردد $keyNum Hz"
                    setOnClickListener {
                        tuneToFrequency(keyNum)
                    }
                } else {
                    val txFreq = currentFreq + SpectralProtocol.DUPLEX_OFFSET
                    text = "📄  [$key] $label   —   طلب ($txFreq Hz) أو انتظر البث"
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
        appendLog("[TX  ] إرسال طلب '$fileName' (رقم $fileId) على $txFreq Hz...")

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
                    appendLog("[ERR ] خطأ أثناء البث: ${e.message}")
                }
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
                isTransmitting.set(false)
                runOnUiThread {
                    appendLog("[TX✓ ] انتهى بث الطلب على $txFreq Hz — بانتظار الرد على $currentFreq Hz")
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
                    appendLog("[ERR ] فشل تهيئة الميكروفون على هذا الجهاز.")
                    stopListening()
                }
                return@thread
            }

            runOnUiThread {
                appendLog("[MIC ] تشغيل الميكروفون: $chosenName (44100 Hz)")
                tvStatus.text = "الحالة: 1/4 مسح التردد $currentFreq Hz..."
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
                runOnUiThread { appendLog("[ERR ] توقف الاستقبال: ${e.message}") }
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
        pbPacket.progress = 0
        tvSignalLabel.text = "قوة إشارة القناة: 0%"
        tvPacketProgress.text = "تقدم الحزمة الجارية: متوقف"
    }

    private fun appendLog(msg: String) {
        val ts = timeFmt.format(Date())
        logLines.addFirst("[$ts] $msg")
        while (logLines.size > 35) logLines.removeLast()
        tvLog.text = logLines.joinToString("\n")
    }
}
