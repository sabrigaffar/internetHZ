package com.spectral.browser

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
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
import android.webkit.WebView
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Inflater
import kotlin.concurrent.thread
import kotlin.math.max

data class TransferBuffer(
    val fileId: Int,
    val pktType: Int,
    val totalChunks: Int,
    val flags: Int,
    val chunks: MutableMap<Int, ByteArray> = HashMap(),
    var completed: Boolean = false
)

data class SavedTurboFile(
    val fileName: String,
    val mediaType: Int,
    val rawBytes: ByteArray,
    val savedLocation: String,
    val receivedAt: String
)

class MainActivity : AppCompatActivity() {

    private lateinit var btnOpenProbe: Button
    private lateinit var btnToggleListen: Button
    private lateinit var btnReqIndex: Button
    private lateinit var btnReqMissing: Button
    private lateinit var btnClearLog: Button
    private lateinit var tvStatus: TextView
    private lateinit var spectrumView: SpectrumView
    private lateinit var tvTransferProgress: TextView
    private lateinit var pbTransfer: ProgressBar
    private lateinit var tvStats: TextView
    private lateinit var tvIndexEmpty: TextView
    private lateinit var indexContainer: LinearLayout
    private lateinit var tvViewerHeader: TextView
    private lateinit var tvSavedPath: TextView
    private lateinit var tvTextViewer: TextView
    private lateinit var webViewer: WebView
    private lateinit var imageViewer: ImageView
    private lateinit var tvCacheHeader: TextView
    private lateinit var cacheContainer: LinearLayout
    private lateinit var tvLog: TextView

    private val isListening = AtomicBoolean(false)
    private val isTransmitting = AtomicBoolean(false)
    private var rxThread: Thread? = null
    @Volatile
    private var demodulator: TurboDemodulator? = null

    private val activeTransfers = HashMap<Int, TransferBuffer>()
    private val savedFiles = LinkedHashMap<String, SavedTurboFile>()
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var lastIncompleteFileId: Int = -1
    private var okChunksCount = 0
    private var crcErrorsCount = 0

    companion object {
        private const val REQ_AUDIO_PERMISSION = 101
        private const val SUBFOLDER_NAME = "SpectralInternet"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnOpenProbe = findViewById(R.id.btnOpenProbe)
        btnToggleListen = findViewById(R.id.btnToggleListen)
        btnReqIndex = findViewById(R.id.btnReqIndex)
        btnReqMissing = findViewById(R.id.btnReqMissing)
        btnClearLog = findViewById(R.id.btnClearLog)
        tvStatus = findViewById(R.id.tvStatus)
        spectrumView = findViewById(R.id.spectrumView)
        tvTransferProgress = findViewById(R.id.tvTransferProgress)
        pbTransfer = findViewById(R.id.pbTransfer)
        tvStats = findViewById(R.id.tvStats)
        tvIndexEmpty = findViewById(R.id.tvIndexEmpty)
        indexContainer = findViewById(R.id.indexContainer)
        tvViewerHeader = findViewById(R.id.tvViewerHeader)
        tvSavedPath = findViewById(R.id.tvSavedPath)
        tvTextViewer = findViewById(R.id.tvTextViewer)
        webViewer = findViewById(R.id.webViewer)
        imageViewer = findViewById(R.id.imageViewer)
        tvCacheHeader = findViewById(R.id.tvCacheHeader)
        cacheContainer = findViewById(R.id.cacheContainer)
        tvLog = findViewById(R.id.tvLog)

        webViewer.settings.javaScriptEnabled = false
        webViewer.settings.defaultTextEncodingName = "utf-8"

        btnOpenProbe.setOnClickListener {
            stopListening()
            startActivity(Intent(this, ProbeActivity::class.java))
        }

        btnToggleListen.setOnClickListener {
            if (isListening.get()) stopListening() else checkPermissionAndStart()
        }

        btnReqIndex.setOnClickListener {
            sendUplinkRequest("INDEX", "طلب فهرس السيرفر")
        }

        btnReqMissing.setOnClickListener {
            val tb = activeTransfers[lastIncompleteFileId]
            if (tb == null || tb.completed) {
                btnReqMissing.visibility = View.GONE
                return@setOnClickListener
            }
            val missing = (0 until tb.totalChunks).filter { !tb.chunks.containsKey(it) }
            if (missing.isEmpty()) {
                btnReqMissing.visibility = View.GONE
                return@setOnClickListener
            }
            val listStr = missing.take(12).joinToString(",")
            sendUplinkRequest("MISS:${tb.fileId}:$listStr", "إعادة بث القطع الناقصة ($listStr)")
        }

        btnClearLog.setOnClickListener {
            logLines.clear()
            tvLog.text = ""
        }

        updateStats()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopListening()
    }

    private fun createDemodulator(): TurboDemodulator {
        return TurboDemodulator(
            minAvgAmp = 0.10,
            listener = object : TurboDemodListener {
                override fun onSpectrum(laneLevels: FloatArray, avgDb: Int, isLocked: Boolean, stageText: String) {
                    runOnUiThread {
                        if (!isListening.get()) return@runOnUiThread
                        spectrumView.updateLevels(laneLevels, isLocked)
                        if (!isTransmitting.get()) {
                            tvStatus.text = "الحالة: $stageText ($avgDb dB)"
                        }
                    }
                }

                override fun onSyncLocked(scorePct: Int) {
                    runOnUiThread {
                        appendLog("[SYNC] قفل تزامن 20 قناة متوازية ($scorePct%)")
                    }
                }

                override fun onChunkHeader(pktType: Int, fileId: Int, chunkIdx: Int, totalChunks: Int, payloadLen: Int, flags: Int) {
                    val mLabel = TurboProtocol.mediaLabel(flags)
                    runOnUiThread {
                        appendLog("[HDR ] ID=$fileId | $mLabel | قطعة ${chunkIdx + 1}/$totalChunks ($payloadLen بايت)")
                        tvTransferProgress.text = "جاري استقبال $mLabel (ID=$fileId) — قطعة ${chunkIdx + 1} من $totalChunks..."
                    }
                }

                override fun onChunkProgress(fileId: Int, chunkIdx: Int, totalChunks: Int, pct: Int) {
                    runOnUiThread {
                        val tb = activeTransfers[fileId]
                        val alreadyDone = tb?.chunks?.size ?: 0
                        val overall = (((alreadyDone * 100) + pct) / max(1, totalChunks)).coerceIn(0, 100)
                        pbTransfer.progress = overall
                    }
                }

                override fun onChunkPacket(
                    pktType: Int,
                    fileId: Int,
                    chunkIdx: Int,
                    totalChunks: Int,
                    flags: Int,
                    payload: ByteArray,
                    crcHex: String
                ) {
                    runOnUiThread {
                        handleChunkReceived(pktType, fileId, chunkIdx, totalChunks, flags, payload, crcHex)
                    }
                }

                override fun onCrcError(fileId: Int, chunkIdx: Int, totalChunks: Int, expectedHex: String, actualHex: String) {
                    runOnUiThread {
                        crcErrorsCount++
                        updateStats()
                        appendLog("[CRC✗] تلف قطعة ${chunkIdx + 1}/$totalChunks (ID=$fileId) | متوقع=$expectedHex وصل=$actualHex")
                        updateMissingButton(fileId)
                    }
                }
            }
        )
    }

    private fun handleChunkReceived(
        pktType: Int,
        fileId: Int,
        chunkIdx: Int,
        totalChunks: Int,
        flags: Int,
        payload: ByteArray,
        crcHex: String
    ) {
        okChunksCount++
        val existing = activeTransfers[fileId]
        val tb = if (existing == null || existing.pktType != pktType || existing.totalChunks != totalChunks || existing.flags != flags) {
            TransferBuffer(fileId, pktType, totalChunks, flags).also { activeTransfers[fileId] = it }
        } else {
            existing
        }
        tb.chunks[chunkIdx] = payload

        val gotCount = tb.chunks.size
        val pct = (gotCount * 100) / max(1, tb.totalChunks)
        pbTransfer.progress = pct
        tvTransferProgress.text = "✓ قطعة ${chunkIdx + 1}/${tb.totalChunks} سليمة ($crcHex) — الإجمالي: $gotCount/${tb.totalChunks} ($pct%)"
        appendLog("[OK ✓] ID=$fileId | قطعة ${chunkIdx + 1}/${tb.totalChunks} (${payload.size}B | CRC=$crcHex)")

        if (gotCount == tb.totalChunks && !tb.completed) {
            tb.completed = true
            btnReqMissing.visibility = View.GONE
            assembleAndFinish(tb)
        } else {
            updateMissingButton(fileId)
        }
        updateStats()
    }

    private fun updateMissingButton(fileId: Int) {
        val tb = activeTransfers[fileId] ?: return
        if (tb.completed || tb.totalChunks <= 1) return
        val missing = (0 until tb.totalChunks).filter { !tb.chunks.containsKey(it) }
        if (missing.isNotEmpty()) {
            lastIncompleteFileId = fileId
            val missStr = missing.take(8).joinToString(",")
            btnReqMissing.text = "طلب القطع الناقصة (ID=$fileId: $missStr)"
            btnReqMissing.visibility = View.VISIBLE
        }
    }

    private fun inflateZlib(input: ByteArray): ByteArray {
        val inflater = Inflater()
        inflater.setInput(input)
        val out = ByteArrayOutputStream(input.size * 2)
        val buf = ByteArray(1024)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    private fun assembleAndFinish(tb: TransferBuffer) {
        val merged = ByteArrayOutputStream()
        for (i in 0 until tb.totalChunks) {
            val part = tb.chunks[i] ?: return
            merged.write(part)
        }
        var data = merged.toByteArray()
        val isCompressed = (tb.flags and TurboProtocol.FLAG_ZLIB) != 0
        if (isCompressed) {
            try {
                data = inflateZlib(data)
            } catch (e: Exception) {
                appendLog("[ERR ] فشل فك ضغط zlib: ${e.message}")
                return
            }
        }

        if (tb.pktType == TurboProtocol.PKT_INDEX) {
            val idxText = String(data, Charsets.UTF_8)
            appendLog("[INDEX] استلام فهرس القرص كاملاً (${data.size} بايت)")
            tvTransferProgress.text = "✓ تم استلام فهرس السيرفر بنجاح!"
            renderIndex(idxText)
            Toast.makeText(this, "تم تحديث فهرس السيرفر!", Toast.LENGTH_SHORT).show()
            return
        }

        // استخراج اسم الملف قبل البايت الصفري \0
        var sepIdx = -1
        for (i in data.indices) {
            if (data[i].toInt() == 0) {
                sepIdx = i
                break
            }
        }
        val rawName = if (sepIdx > 0) String(data, 0, sepIdx, Charsets.UTF_8) else "file_${tb.fileId}.bin"
        val fileBytes = if (sepIdx >= 0) data.copyOfRange(sepIdx + 1, data.size) else data
        val safeName = sanitizeFileName(rawName)
        val mediaType = (tb.flags shr 1) and 0x07

        val savedPath = saveFileToPhoneStorage(safeName, fileBytes, mediaType)
        val record = SavedTurboFile(
            fileName = safeName,
            mediaType = mediaType,
            rawBytes = fileBytes,
            savedLocation = savedPath,
            receivedAt = timeFmt.format(Date())
        )
        savedFiles[safeName] = record

        tvTransferProgress.text = "✓ اكتمل استلام وحفظ '$safeName' (${fileBytes.size} بايت)!"
        appendLog("[SAVE] حفظ '$safeName' (${fileBytes.size} بايت) -> $savedPath")
        displayFile(record)
        renderCacheList()
        Toast.makeText(this, "تم استلام وحفظ $safeName بنجاح!", Toast.LENGTH_SHORT).show()
    }

    private fun renderIndex(raw: String) {
        indexContainer.removeAllViews()
        if (raw.isBlank() || raw == "EMPTY") {
            tvIndexEmpty.visibility = View.VISIBLE
            tvIndexEmpty.text = "المجلد فارغ."
            return
        }
        tvIndexEmpty.visibility = View.GONE

        for (entry in raw.split("|")) {
            val parts = entry.split(":")
            if (parts.size < 2) continue
            val id = parts[0].trim()
            val name = parts[1].trim()
            val sz = if (parts.size >= 3) parts[2].trim() else ""
            val kind = if (parts.size >= 4) parts[3].trim() else "FILE"
            val icon = when (kind) {
                "WEB" -> "🌐"
                "IMG" -> "🖼️"
                "TXT" -> "📄"
                else -> "📦"
            }

            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundColor(0xFF1E293B.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 8, 0, 0)
                layoutParams = lp
                setPadding(20, 18, 20, 18)
                text = "$icon  [$id] $name  (${sz} B)"
                setOnClickListener {
                    sendUplinkRequest("FILE:$id", "طلب بث $name")
                }
            }
            indexContainer.addView(btn)
        }
    }

    private fun displayFile(rec: SavedTurboFile) {
        tvViewerHeader.text = "الملف المستلم: ${rec.fileName} (${rec.rawBytes.size} بايت)"
        tvSavedPath.text = "محفوظ فعلياً في: ${rec.savedLocation}"

        tvTextViewer.visibility = View.GONE
        webViewer.visibility = View.GONE
        imageViewer.visibility = View.GONE

        when (rec.mediaType) {
            TurboProtocol.MEDIA_HTML -> {
                val htmlStr = String(rec.rawBytes, Charsets.UTF_8)
                webViewer.visibility = View.VISIBLE
                webViewer.loadDataWithBaseURL(null, htmlStr, "text/html", "utf-8", null)
            }
            TurboProtocol.MEDIA_IMAGE -> {
                val bmp = BitmapFactory.decodeByteArray(rec.rawBytes, 0, rec.rawBytes.size)
                if (bmp != null) {
                    imageViewer.setImageBitmap(bmp)
                    imageViewer.visibility = View.VISIBLE
                } else {
                    tvTextViewer.visibility = View.VISIBLE
                    tvTextViewer.text = "تم حفظ ملف الصورة (${rec.rawBytes.size} بايت) في ${rec.savedLocation}"
                }
            }
            else -> {
                tvTextViewer.visibility = View.VISIBLE
                tvTextViewer.text = String(rec.rawBytes, Charsets.UTF_8)
            }
        }
    }

    private fun renderCacheList() {
        tvCacheHeader.text = "الملفات المحفوظة على الهاتف (${savedFiles.size})"
        cacheContainer.removeAllViews()
        for (rec in savedFiles.values.reversed()) {
            val icon = when (rec.mediaType) {
                TurboProtocol.MEDIA_HTML -> "🌐"
                TurboProtocol.MEDIA_IMAGE -> "🖼️"
                else -> "💾"
            }
            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 13f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundColor(0xFF17253B.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 6, 0, 0)
                layoutParams = lp
                setPadding(18, 14, 18, 14)
                text = "$icon  ${rec.fileName}  (${rec.rawBytes.size}B | ${rec.receivedAt})"
                setOnClickListener { displayFile(rec) }
            }
            cacheContainer.addView(btn)
        }
    }

    private fun mimeForFile(name: String, mediaType: Int): String {
        val low = name.lowercase(Locale.US)
        return when {
            low.endsWith(".html") || low.endsWith(".htm") || mediaType == TurboProtocol.MEDIA_HTML -> "text/html"
            low.endsWith(".png") -> "image/png"
            low.endsWith(".jpg") || low.endsWith(".jpeg") -> "image/jpeg"
            low.endsWith(".webp") -> "image/webp"
            mediaType == TurboProtocol.MEDIA_TEXT || low.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private fun sanitizeFileName(name: String): String {
        val cleaned = name.replace(Regex("[^a-zA-Z0-9._\\-\\u0600-\\u06FF]"), "_")
        return if (cleaned.isBlank()) "spectral_file.bin" else cleaned
    }

    private fun saveFileToPhoneStorage(fileName: String, bytes: ByteArray, mediaType: Int): String {
        val mime = mimeForFile(fileName, mediaType)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER_NAME/"
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                var existingUri = run {
                    val proj = arrayOf(MediaStore.Downloads._ID)
                    val sel = "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?"
                    contentResolver.query(collection, proj, sel, arrayOf(fileName, relPath), null)?.use { c ->
                        if (c.moveToFirst()) ContentUris.withAppendedId(collection, c.getLong(0)) else null
                    }
                }
                if (existingUri == null) {
                    val vals = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                    }
                    existingUri = contentResolver.insert(collection, vals)
                }
                if (existingUri != null) {
                    contentResolver.openOutputStream(existingUri, "wt")?.use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                    return "Downloads/$SUBFOLDER_NAME/$fileName"
                }
            } catch (e: Exception) {
                appendLog("[WARN] حفظ بديل: ${e.message}")
            }
        }
        return try {
            val baseDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            val folder = File(baseDir, SUBFOLDER_NAME)
            if (!folder.exists()) folder.mkdirs()
            val outFile = File(folder, fileName)
            outFile.writeBytes(bytes)
            outFile.absolutePath
        } catch (e: Exception) {
            "ذاكرة مؤقتة (${e.message})"
        }
    }

    private fun sendUplinkRequest(cmd: String, label: String) {
        if (isTransmitting.get()) return
        isTransmitting.set(true)
        tvStatus.text = "جاري بث نبضة إيقاظ السيرفر ($label) على 6.2-7.0 kHz..."
        appendLog("[TX  ] بث طلب '$cmd' (6201-7020 Hz) لإيقاظ السيرفر...")

        thread(name = "TurboTxThread") {
            var track: AudioTrack? = null
            try {
                val pcm = TurboProtocol.synthesizeUplinkRequestPcm(cmd, 0.85)
                val minBuf = AudioTrack.getMinBufferSize(
                    TurboProtocol.SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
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
                            .setSampleRate(TurboProtocol.SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, pcm.size * 2))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                track.write(pcm, 0, pcm.size)
                track.play()
                val durMs = (pcm.size * 1000L) / TurboProtocol.SAMPLE_RATE + 120L
                Thread.sleep(durMs)
            } catch (e: Exception) {
                runOnUiThread { appendLog("[ERR ] خطأ بث الطلب: ${e.message}") }
            } finally {
                try {
                    track?.stop()
                    track?.release()
                } catch (_: Exception) {
                }
                isTransmitting.set(false)
                runOnUiThread {
                    appendLog("[TX✓ ] انتهى بث الطلب — بانتظار البث السريع على 20 قناة")
                }
            }
        }
    }

    private fun checkPermissionAndStart() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERMISSION)
            return
        }
        startListening()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startListening()
        } else {
            Toast.makeText(this, "إذن الميكروفون مطلوب للاستقبال", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startListening() {
        if (isListening.getAndSet(true)) return
        btnToggleListen.text = "إيقاف الاستقبال"
        btnToggleListen.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_red))
        demodulator = createDemodulator()

        rxThread = thread(name = "TurboRxThread") {
            val minBuf = AudioRecord.getMinBufferSize(
                TurboProtocol.SAMPLE_RATE,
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
            var srcName = ""
            for ((src, name) in sources) {
                try {
                    val rec = AudioRecord(src, TurboProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                    if (rec.state == AudioRecord.STATE_INITIALIZED) {
                        recorder = rec
                        srcName = name
                        break
                    } else rec.release()
                } catch (_: Exception) {
                }
            }
            if (recorder == null) {
                isListening.set(false)
                runOnUiThread {
                    appendLog("[ERR ] تعذر فتح الميكروفون.")
                    stopListening()
                }
                return@thread
            }

            runOnUiThread {
                appendLog("[MIC ] الاستعداد الصامت نشط ($srcName | 20 قناة متوازية)")
            }

            val chunk = ShortArray(2048)
            try {
                recorder.startRecording()
                while (isListening.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0 && !isTransmitting.get()) {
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
        btnToggleListen.text = "تفعيل الاستعداد الصامت"
        btnToggleListen.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
        tvStatus.text = "الحالة: متوقف"
        spectrumView.clearLevels()
    }

    private fun updateStats() {
        tvStats.text = "القطع السليمة: $okChunksCount | أخطاء CRC-16: $crcErrorsCount | ملفات مكتملة: ${savedFiles.size}"
    }

    private fun appendLog(msg: String) {
        val ts = timeFmt.format(Date())
        logLines.addFirst("[$ts] $msg")
        while (logLines.size > 40) logLines.removeLast()
        tvLog.text = logLines.joinToString("\n")
    }
}
