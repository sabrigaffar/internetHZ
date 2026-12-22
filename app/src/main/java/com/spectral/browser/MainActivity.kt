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
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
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

    private lateinit var tvSubtitle: TextView
    private lateinit var btnSwitchEngine: Button
    private lateinit var btnOpenSdr: Button
    private lateinit var btnOpenProbe: Button
    private lateinit var btnToggleListen: Button
    private lateinit var btnReqIndex: Button
    private lateinit var btnClearLog: Button
    private lateinit var tvStatus: TextView
    private lateinit var spectrumView: SpectrumView
    private lateinit var tvHyperMetrics: TextView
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
    private var useHyperEngine = true
    private var rxThread: Thread? = null

    @Volatile
    private var hyperDemod: HyperLiveDemodulator? = null
    @Volatile
    private var legacyDemod: TurboDemodulator? = null

    private val activeTransfers = HashMap<Int, TransferBuffer>()
    private val savedFiles = LinkedHashMap<String, SavedTurboFile>()
    private val logLines = ArrayDeque<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var deltaDashboardLoaded = false
    private var pendingDeltaJson: String? = null

    private var okPacketsCount = 0
    private var errorPacketsCount = 0
    private var totalRsRepairedBytes = 0
    private var deltaUpdatesCount = 0
    private var lastModeLabel = "—"
    private var lastEvmDb = 0.0

    companion object {
        private const val REQ_AUDIO_PERMISSION = 101
        private const val SUBFOLDER_NAME = "SpectralInternet"

        private val FALLBACK_DELTA_HTML = """<!DOCTYPE html><html lang="ar" dir="rtl"><head><meta charset="utf-8">
<style>
body{background:#0b1220;color:#f1f5f9;font-family:sans-serif;margin:0;padding:12px}
.hdr{display:flex;justify-content:space-between;align-items:center;background:#131f33;border:1px solid #10b981;border-radius:10px;padding:8px 12px;margin-bottom:10px}
.dot{display:inline-block;width:9px;height:9px;border-radius:50%;background:#10b981;margin-left:6px}
.title{color:#00d4ff;font-size:15px;font-weight:bold}
.sub{color:#94a3b8;font-size:11px}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-bottom:10px}
.card{background:#131f33;border:1px solid #233554;border-radius:10px;padding:10px;transition:background .35s,border-color .35s}
.card.flash{background:#10382e;border-color:#10b981}
.ck{color:#94a3b8;font-size:11px} .cv{font-size:17px;font-weight:bold;color:#f8fafc;margin:3px 0}
.cd{font-size:11px;font-weight:bold} .up{color:#10b981} .dn{color:#ef4444}
.item{background:#131f33;border-right:3px solid #00d4ff;border-radius:8px;padding:8px 10px;margin-bottom:6px;font-size:12.5px}
.it-ts{color:#94a3b8;font-size:10.5px;margin-bottom:2px}
</style></head><body>
<div class="hdr">
  <div><div class="title"><span class="dot"></span>بث Hyper-Live اللحظي (التحاق فوري)</div><div class="sub" id="sub">تحديث Delta-DOM بدون إنترنت</div></div>
  <div class="sub" id="clock">--:--:--</div>
</div>
<div class="grid" id="grid"></div>
<div id="feed"></div>
<script>
const grid = document.getElementById('grid');
const feed = document.getElementById('feed');
function renderCard(c, flash) {
  let el = document.getElementById('c_' + c.id);
  if (!el) { el = document.createElement('div'); el.id = 'c_' + c.id; el.className = 'card'; grid.appendChild(el); }
  const cls = (c.chg && c.chg.startsWith('-')) ? 'dn' : 'up';
  el.innerHTML = '<div class="ck">' + c.k + '</div><div class="cv">' + c.v + '</div><div class="cd ' + cls + '">' + (c.chg || '') + '</div>';
  if (flash) { el.classList.add('flash'); setTimeout(function(){ el.classList.remove('flash'); }, 450); }
}
function addFeedItem(it) {
  const d = document.createElement('div');
  d.className = 'item';
  d.innerHTML = '<div class="it-ts">' + (it.t || '') + '</div><div>' + it.m + '</div>';
  feed.insertBefore(d, feed.firstChild);
  while (feed.children.length > 12) feed.removeChild(feed.lastChild);
}
window.applySpectralDelta = function(patch) {
  if (patch.ts) document.getElementById('clock').textContent = patch.ts;
  if (patch.sub) document.getElementById('sub').textContent = patch.sub;
  if (patch.cards) patch.cards.forEach(function(c){ renderCard(c, true); });
  if (patch.msg) addFeedItem({t: patch.ts || '', m: patch.msg});
  if (patch.items) patch.items.slice().reverse().forEach(function(it){ addFeedItem(it); });
};
</script></body></html>"""
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvSubtitle = findViewById(R.id.tvSubtitle)
        btnSwitchEngine = findViewById(R.id.btnSwitchEngine)
        btnOpenSdr = findViewById(R.id.btnOpenSdr)
        btnOpenProbe = findViewById(R.id.btnOpenProbe)
        btnToggleListen = findViewById(R.id.btnToggleListen)
        btnReqIndex = findViewById(R.id.btnReqIndex)
        btnClearLog = findViewById(R.id.btnClearLog)
        tvStatus = findViewById(R.id.tvStatus)
        spectrumView = findViewById(R.id.spectrumView)
        tvHyperMetrics = findViewById(R.id.tvHyperMetrics)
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

        // Safe 100% offline WebView with JS enabled strictly for local Delta-DOM patching
        webViewer.settings.javaScriptEnabled = true
        webViewer.settings.blockNetworkLoads = true
        webViewer.settings.allowFileAccess = false
        webViewer.settings.defaultTextEncodingName = "utf-8"
        webViewer.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val pending = pendingDeltaJson
                if (pending != null && deltaDashboardLoaded) {
                    pendingDeltaJson = null
                    injectDeltaJsonIntoWebView(pending)
                }
            }
        }

        btnOpenSdr.setOnClickListener {
            stopListening()
            startActivity(Intent(this, SdrActivity::class.java))
        }

        btnOpenProbe.setOnClickListener {
            stopListening()
            startActivity(Intent(this, ProbeActivity::class.java))
        }

        btnSwitchEngine.setOnClickListener {
            val wasRunning = isListening.get()
            if (wasRunning) stopListening()
            useHyperEngine = !useHyperEngine
            updateEngineLabels()
            if (wasRunning) startListening()
        }

        btnToggleListen.setOnClickListener {
            if (isListening.get()) stopListening() else checkPermissionAndStart()
        }

        btnReqIndex.setOnClickListener {
            sendUplinkRequest("INDEX", "طلب فهرس السيرفر")
        }

        btnClearLog.setOnClickListener {
            logLines.clear()
            tvLog.text = ""
        }

        updateEngineLabels()
        updateStats()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopListening()
    }

    private fun updateEngineLabels() {
        if (useHyperEngine) {
            btnSwitchEngine.text = "المحرك: ⚡ Hyper v2.0"
            tvSubtitle.text = "360 حاملة OFDM (0.5-17.7 kHz) | حتى 82.7 kbps + Reed-Solomon + Delta-DOM"
            appendLog("[MODE] تفعيل محرك Hyper-Live v2.0 (متوافق مع server_hyper.py)")
        } else {
            btnSwitchEngine.text = "المحرك: 📡 Turbo v1.1"
            tvSubtitle.text = "وضع التوافق الخلفي: 20 قناة متوازية (~1.38 kbps — متوافق مع server_turbo.py)"
            appendLog("[MODE] تفعيل محرك Turbo v1.1 الكلاسيكي (متوافق مع server_turbo.py)")
        }
    }

    private fun createHyperDemodulator(): HyperLiveDemodulator {
        return HyperLiveDemodulator(object : HyperDemodListener {
            override fun onWidebandSpectrum(bars32: FloatArray, avgDb: Int, isLocked: Boolean, statusText: String) {
                runOnUiThread {
                    if (!isListening.get()) return@runOnUiThread
                    spectrumView.updateLevels(bars32, isLocked)
                    if (!isTransmitting.get()) {
                        tvStatus.text = "الحالة: $statusText ($avgDb dB)"
                    }
                }
            }

            override fun onHyperPacket(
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
            ) {
                runOnUiThread {
                    handleHyperPacket(mode, pktType, streamId, seqIdx, totalChunks, flags, payload, rsFixedBytes, evmDb, burstMs)
                }
            }

            override fun onHyperError(reason: String, mode: Int, evmDb: Double) {
                runOnUiThread {
                    errorPacketsCount++
                    lastModeLabel = HyperProtocol.modeName(mode)
                    lastEvmDb = evmDb
                    updateStats()
                    appendLog(String.format(Locale.US, "[ERR✗] %s | %s | EVM=%.1f dB", reason, lastModeLabel, evmDb))
                }
            }
        })
    }

    private fun handleHyperPacket(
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
    ) {
        okPacketsCount++
        totalRsRepairedBytes += rsFixedBytes
        lastModeLabel = HyperProtocol.modeName(mode)
        lastEvmDb = evmDb

        val rsTag = if (rsFixedBytes > 0) " | RS أصلح ${rsFixedBytes}B ✓" else ""
        val typeName = HyperProtocol.pktTypeName(pktType)

        if (pktType == HyperProtocol.PKT_LIVE_SNAPSHOT || pktType == HyperProtocol.PKT_DELTA_STREAM || pktType == HyperProtocol.PKT_INDEX) {
            var data = payload
            if ((flags and HyperProtocol.FLAG_ZLIB) != 0) {
                try {
                    data = inflateZlib(data)
                } catch (e: Exception) {
                    appendLog("[ERR ] فشل فك ضغط zlib: ${e.message}")
                    updateStats()
                    return
                }
            }

            pbTransfer.progress = 100
            when (pktType) {
                HyperProtocol.PKT_LIVE_SNAPSHOT -> {
                    val htmlStr = String(data, Charsets.UTF_8)
                    deltaDashboardLoaded = true
                    pendingDeltaJson = null
                    showLiveWebDashboard(htmlStr, "لوحة البث اللحظي ($lastModeLabel | ${burstMs}ms)")
                    tvTransferProgress.text = "⚡ تم فتح لوحة البث اللحظي في ${burstMs}ms (${data.size}B | EVM=${String.format(Locale.US, "%.1f", evmDb)} dB)$rsTag"
                    appendLog(String.format(Locale.US, "[LIVE⚡] لوحة حية | %s | %dms | %dB | EVM=%.1fdB%s", lastModeLabel, burstMs, data.size, evmDb, rsTag))
                }
                HyperProtocol.PKT_DELTA_STREAM -> {
                    val jsonStr = String(data, Charsets.UTF_8)
                    deltaUpdatesCount++
                    if (!deltaDashboardLoaded) {
                        deltaDashboardLoaded = true
                        pendingDeltaJson = jsonStr
                        showLiveWebDashboard(FALLBACK_DELTA_HTML, "بث Hyper-Live اللحظي (التحاق فوري)")
                    } else {
                        injectDeltaJsonIntoWebView(jsonStr)
                    }
                    tvTransferProgress.text = "⚡ Delta #$deltaUpdatesCount وصل في ${burstMs}ms ($lastModeLabel | EVM=${String.format(Locale.US, "%.1f", evmDb)} dB)$rsTag"
                    appendLog(String.format(Locale.US, "[DELTA⚡] #%d | %s | %dms | %dB | EVM=%.1fdB%s", deltaUpdatesCount, lastModeLabel, burstMs, data.size, evmDb, rsTag))
                }
                HyperProtocol.PKT_INDEX -> {
                    val idxText = String(data, Charsets.UTF_8)
                    tvTransferProgress.text = "✓ فهرس السيرفر وصل في ${burstMs}ms ($lastModeLabel)$rsTag"
                    appendLog(String.format(Locale.US, "[INDEX✓] %s | %dms | %dB | EVM=%.1fdB%s", lastModeLabel, burstMs, data.size, evmDb, rsTag))
                    renderIndex(idxText)
                }
            }
            updateStats()
            return
        }

        val existing = activeTransfers[streamId]
        val tb = if (existing == null || existing.pktType != pktType || existing.totalChunks != totalChunks || existing.flags != flags) {
            TransferBuffer(streamId, pktType, totalChunks, flags).also { activeTransfers[streamId] = it }
        } else {
            existing
        }
        tb.chunks[seqIdx] = payload
        val gotCount = tb.chunks.size
        val pct = (gotCount * 100) / max(1, tb.totalChunks)
        pbTransfer.progress = pct
        tvTransferProgress.text = "⚡ $typeName ($lastModeLabel): قطعة ${seqIdx + 1}/${tb.totalChunks} في ${burstMs}ms (EVM=${String.format(Locale.US, "%.1f", evmDb)} dB)$rsTag"
        appendLog(String.format(Locale.US, "[OK ⚡] ID=%d | %s | قطعة %d/%d (%dB | %dms | EVM=%.1fdB%s)", streamId, lastModeLabel, seqIdx + 1, totalChunks, payload.size, burstMs, evmDb, rsTag))

        if (gotCount == tb.totalChunks && !tb.completed) {
            tb.completed = true
            assembleAndFinishFile(tb, burstMs)
        }
        updateStats()
    }

    private fun showLiveWebDashboard(htmlStr: String, headerText: String) {
        tvViewerHeader.text = "⚡ $headerText"
        tvSavedPath.text = "تحديث DOM حي مباشر بدون إعادة تحميل الصفحة (وضع أوفلاين)"
        tvTextViewer.visibility = View.GONE
        imageViewer.visibility = View.GONE
        webViewer.visibility = View.VISIBLE
        webViewer.loadDataWithBaseURL("https://spectral.local/", htmlStr, "text/html", "utf-8", null)
    }

    private fun injectDeltaJsonIntoWebView(jsonStr: String) {
        tvTextViewer.visibility = View.GONE
        imageViewer.visibility = View.GONE
        webViewer.visibility = View.VISIBLE
        val quoted = JSONObject.quote(jsonStr)
        val js = "try{if(window.applySpectralDelta){window.applySpectralDelta(JSON.parse($quoted));}}catch(e){}"
        webViewer.evaluateJavascript(js, null)
    }

    private fun createLegacyDemodulator(): TurboDemodulator {
        return TurboDemodulator(
            minAvgAmp = 0.10,
            listener = object : TurboDemodListener {
                override fun onSpectrum(laneLevels: FloatArray, avgDb: Int, isLocked: Boolean, stageText: String) {
                    runOnUiThread {
                        if (!isListening.get()) return@runOnUiThread
                        spectrumView.updateLevels(laneLevels, isLocked)
                        if (!isTransmitting.get()) tvStatus.text = "الحالة: $stageText ($avgDb dB)"
                    }
                }
                override fun onSyncLocked(scorePct: Int) {
                    runOnUiThread { appendLog("[SYNC] قفل 20 قناة Turbo v1.1 ($scorePct%)") }
                }
                override fun onChunkHeader(pktType: Int, fileId: Int, chunkIdx: Int, totalChunks: Int, payloadLen: Int, flags: Int) {
                    runOnUiThread { tvTransferProgress.text = "Turbo v1.1: قطعة ${chunkIdx + 1}/$totalChunks ($payloadLen بايت)..." }
                }
                override fun onChunkProgress(fileId: Int, chunkIdx: Int, totalChunks: Int, pct: Int) {
                    runOnUiThread {
                        val tb = activeTransfers[fileId]
                        val done = tb?.chunks?.size ?: 0
                        pbTransfer.progress = (((done * 100) + pct) / max(1, totalChunks)).coerceIn(0, 100)
                    }
                }
                override fun onChunkPacket(pktType: Int, fileId: Int, chunkIdx: Int, totalChunks: Int, flags: Int, payload: ByteArray, crcHex: String) {
                    runOnUiThread {
                        okPacketsCount++
                        lastModeLabel = "Turbo v1.1 (1.38k)"
                        val existing = activeTransfers[fileId]
                        val tb = if (existing == null || existing.pktType != pktType || existing.totalChunks != totalChunks || existing.flags != flags) {
                            TransferBuffer(fileId, pktType, totalChunks, flags).also { activeTransfers[fileId] = it }
                        } else existing
                        tb.chunks[chunkIdx] = payload
                        val gotCount = tb.chunks.size
                        pbTransfer.progress = (gotCount * 100) / max(1, tb.totalChunks)
                        appendLog("[OK ✓] Turbo v1.1 ID=$fileId | قطعة ${chunkIdx + 1}/${tb.totalChunks} ($crcHex)")
                        if (gotCount == tb.totalChunks && !tb.completed) {
                            tb.completed = true
                            assembleAndFinishFile(tb, 0)
                        }
                        updateStats()
                    }
                }
                override fun onCrcError(fileId: Int, chunkIdx: Int, totalChunks: Int, expectedHex: String, actualHex: String) {
                    runOnUiThread {
                        errorPacketsCount++
                        updateStats()
                        appendLog("[CRC✗] Turbo v1.1 تلف قطعة ${chunkIdx + 1}/$totalChunks")
                    }
                }
            }
        )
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

    private fun assembleAndFinishFile(tb: TransferBuffer, lastBurstMs: Int) {
        val merged = ByteArrayOutputStream()
        for (i in 0 until tb.totalChunks) {
            val part = tb.chunks[i] ?: return
            merged.write(part)
        }
        var data = merged.toByteArray()
        val isCompressed = (tb.flags and HyperProtocol.FLAG_ZLIB) != 0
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
            appendLog("[INDEX] استلام فهرس القرص (${data.size} بايت)")
            renderIndex(idxText)
            return
        }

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

        val msInfo = if (lastBurstMs > 0) " (${lastBurstMs}ms)" else ""
        tvTransferProgress.text = "✓ اكتمل وحُفظ '$safeName' (${fileBytes.size} بايت)$msInfo!"
        appendLog("[SAVE] '$safeName' (${fileBytes.size}B) -> $savedPath")
        displayFile(record)
        renderCacheList()
        Toast.makeText(this, "تم استلام وحفظ $safeName!", Toast.LENGTH_SHORT).show()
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
            val low = name.lowercase(Locale.US)
            val icon = when {
                low.endsWith(".html") || low.endsWith(".htm") -> "🌐"
                low.endsWith(".png") || low.endsWith(".jpg") || low.endsWith(".webp") -> "🖼️"
                else -> "📄"
            }
            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 13.5f
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setBackgroundColor(0xFF1E293B.toInt())
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.setMargins(0, 6, 0, 0)
                layoutParams = lp
                setPadding(18, 14, 18, 14)
                text = "$icon  [$id] $name  (${sz} B)"
                setOnClickListener {
                    sendUplinkRequest("FILE:$id", "طلب بث $name")
                }
            }
            indexContainer.addView(btn)
        }
    }

    private fun displayFile(rec: SavedTurboFile) {
        deltaDashboardLoaded = false
        tvViewerHeader.text = "الملف المستلم: ${rec.fileName} (${rec.rawBytes.size} بايت)"
        tvSavedPath.text = "محفوظ فعلياً في: ${rec.savedLocation}"

        tvTextViewer.visibility = View.GONE
        webViewer.visibility = View.GONE
        imageViewer.visibility = View.GONE

        when (rec.mediaType) {
            HyperProtocol.MEDIA_HTML, HyperProtocol.MEDIA_LIVE_DASH -> {
                val htmlStr = String(rec.rawBytes, Charsets.UTF_8)
                webViewer.visibility = View.VISIBLE
                webViewer.loadDataWithBaseURL("https://spectral.local/", htmlStr, "text/html", "utf-8", null)
            }
            HyperProtocol.MEDIA_IMAGE -> {
                val bmp = BitmapFactory.decodeByteArray(rec.rawBytes, 0, rec.rawBytes.size)
                if (bmp != null) {
                    imageViewer.setImageBitmap(bmp)
                    imageViewer.visibility = View.VISIBLE
                } else {
                    tvTextViewer.visibility = View.VISIBLE
                    tvTextViewer.text = "تم حفظ الصورة (${rec.rawBytes.size} بايت) في ${rec.savedLocation}"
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
                HyperProtocol.MEDIA_HTML -> "🌐"
                HyperProtocol.MEDIA_IMAGE -> "🖼️"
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
                setPadding(16, 12, 16, 12)
                text = "$icon  ${rec.fileName}  (${rec.rawBytes.size}B | ${rec.receivedAt})"
                setOnClickListener { displayFile(rec) }
            }
            cacheContainer.addView(btn)
        }
    }

    private fun mimeForFile(name: String, mediaType: Int): String {
        val low = name.lowercase(Locale.US)
        return when {
            low.endsWith(".html") || low.endsWith(".htm") || mediaType == HyperProtocol.MEDIA_HTML -> "text/html"
            low.endsWith(".png") -> "image/png"
            low.endsWith(".jpg") || low.endsWith(".jpeg") -> "image/jpeg"
            low.endsWith(".webp") -> "image/webp"
            mediaType == HyperProtocol.MEDIA_TEXT || low.endsWith(".txt") -> "text/plain"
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
        tvStatus.text = "جاري بث نبضة الطلب ($label)..."
        appendLog("[TX  ] بث طلب '$cmd'")

        thread(name = "SpectralTxThread") {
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

        if (useHyperEngine) {
            hyperDemod = createHyperDemodulator()
            legacyDemod = null
        } else {
            legacyDemod = createLegacyDemodulator()
            hyperDemod = null
        }

        rxThread = thread(name = "HyperRxThread") {
            val minBuf = AudioRecord.getMinBufferSize(
                HyperProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = maxOf(minBuf * 4, 16384)
            val sources = listOf(
                MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED (خام)",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
            var recorder: AudioRecord? = null
            var srcName = ""
            for ((src, name) in sources) {
                try {
                    val rec = AudioRecord(src, HyperProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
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
                val engName = if (useHyperEngine) "Hyper-Live v2.0 (360 حاملة)" else "Turbo v1.1 (20 قناة)"
                appendLog("[MIC ] الاستقبال نشط ($srcName | $engName)")
            }

            val chunk = ShortArray(2048)
            try {
                recorder.startRecording()
                while (isListening.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read > 0 && !isTransmitting.get()) {
                        if (useHyperEngine) {
                            hyperDemod?.feed(chunk, read)
                        } else {
                            legacyDemod?.feed(chunk, read)
                        }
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
        val prevThread = rxThread
        rxThread = null
        if (prevThread != null && prevThread != Thread.currentThread()) {
            try {
                prevThread.join(450)
            } catch (_: InterruptedException) {
            }
        }
        btnToggleListen.text = "تفعيل الاستقبال اللحظي ⚡"
        btnToggleListen.setBackgroundColor(ContextCompat.getColor(this, R.color.accent_green))
        tvStatus.text = "الحالة: متوقف"
        spectrumView.clearLevels()
    }

    private fun updateStats() {
        val evmStr = if (lastEvmDb > 0.0) String.format(Locale.US, "%.1f dB", lastEvmDb) else "—"
        tvHyperMetrics.text = "السرعة: $lastModeLabel | EVM: $evmStr | RS أصلح: ${totalRsRepairedBytes}B | دلتا: $deltaUpdatesCount"
        tvStats.text = "حزم سليمة: $okPacketsCount | أخطاء: $errorPacketsCount | ملفات مكتملة: ${savedFiles.size}"
    }

    private fun appendLog(msg: String) {
        val ts = timeFmt.format(Date())
        logLines.addFirst("[$ts] $msg")
        while (logLines.size > 45) logLines.removeLast()
        tvLog.text = logLines.joinToString("\n")
    }
}
