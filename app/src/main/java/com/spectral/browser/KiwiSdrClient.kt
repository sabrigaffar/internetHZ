package com.spectral.browser

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

data class KiwiStation(
    val name: String,
    val host: String,
    val port: Int,
    val snr: Int
)

data class SdrLiveStats(
    val source: String,
    val freqKhz: Double,
    val sampleRate: Double,
    val sMeterDbm: Double,
    val qrnSpikes: Int,
    val crestDb: Double
)

object KiwiSdrClient {

    private val FALLBACK_STATIONS = listOf(
        KiwiStation("Montana HF SDR (Public)", "mtkiwi.proxy.kiwisdr.com", 8073, 43),
        KiwiStation("Milford PA USA (K3FEF)", "kiwisdr.k3fef.com", 8073, 41),
        KiwiStation("Greece / Athens (SV1BTL)", "sv1btl.no-ip.org", 8073, 36),
        KiwiStation("Netherlands (PI4THT)", "kiwisdr.pi4tht.nl", 8073, 35),
        KiwiStation("Hungary Dipole", "kiwisdr.dfm.hu", 8073, 37)
    )

    fun discoverStations(limit: Int = 10): List<KiwiStation> {
        val found = ArrayList<KiwiStation>()
        try {
            val conn = (URL("http://rx.linkfanel.net/kiwisdr_com.js").openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "SpectralBrowser/3.0")
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                val buf = CharArray(350_000)
                val n = r.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
            conn.disconnect()

            val objRegex = Regex("\\{([^{}]{30,1200})\\}")
            val urlRe = Regex("\"url\"\\s*:\\s*\"(https?://[^\"]+)\"")
            val nameRe = Regex("\"name\"\\s*:\\s*\"([^\"]{1,70})\"")
            val uRe = Regex("\"users\"\\s*:\\s*\"?(\\d+)\"?")
            val umRe = Regex("\"users_max\"\\s*:\\s*\"?(\\d+)\"?")
            val snrRe = Regex("\"snr\"\\s*:\\s*\"?(\\d+)")

            for (m in objRegex.findAll(text)) {
                val blk = m.groupValues[1]
                val uStr = urlRe.find(blk)?.groupValues?.get(1) ?: continue
                val parsed = try { URL(uStr) } catch (_: Exception) { continue }
                val host = parsed.host ?: continue
                if (host.isBlank()) continue
                val port = if (parsed.port > 0) parsed.port else 8073
                val uCur = uRe.find(blk)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val uMax = umRe.find(blk)?.groupValues?.get(1)?.toIntOrNull() ?: 4
                if (uMax > 0 && uCur >= uMax) continue
                val nm = nameRe.find(blk)?.groupValues?.get(1) ?: host
                val snr = snrRe.find(blk)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                found.add(KiwiStation(nm.take(45), host, port, snr))
            }
        } catch (_: Exception) {
        }
        if (found.isEmpty()) return FALLBACK_STATIONS
        return found.sortedByDescending { it.snr }.take(limit)
    }

    private class MinimalWs(val host: String, val port: Int, path: String) {
        val sock = Socket()
        val inp: BufferedInputStream
        val out: OutputStream
        private val rng = SecureRandom()

        init {
            sock.connect(InetSocketAddress(host, port), 8000)
            sock.soTimeout = 9000
            inp = BufferedInputStream(sock.getInputStream(), 16384)
            out = sock.getOutputStream()

            val keyBytes = ByteArray(16)
            rng.nextBytes(keyBytes)
            val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
            val req = "GET $path HTTP/1.1\r\n" +
                "Host: $host:$port\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n" +
                "Origin: http://$host:$port\r\n" +
                "User-Agent: SpectralBrowser/3.0\r\n\r\n"
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.flush()

            // Read HTTP headers up to \r\n\r\n
            val hdrBuf = ByteArrayOutputStream()
            var state = 0
            while (state < 4) {
                val b = inp.read()
                if (b < 0) throw Exception("انقطع الاتصال قبل المصافحة")
                hdrBuf.write(b)
                state = when {
                    (state == 0 || state == 2) && b == '\r'.code -> state + 1
                    (state == 1 || state == 3) && b == '\n'.code -> state + 1
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
            val firstLine = hdrBuf.toString("US-ASCII").lineSequence().firstOrNull() ?: ""
            if (!firstLine.contains("101")) throw Exception("رفض WebSocket: $firstLine")
        }

        private fun readExact(n: Int): ByteArray {
            val buf = ByteArray(n)
            var got = 0
            while (got < n) {
                val r = inp.read(buf, got, n - got)
                if (r < 0) throw Exception("أغلق السيرفر الاتصال")
                got += r
            }
            return buf
        }

        fun sendText(text: String) {
            val payload = text.toByteArray(Charsets.UTF_8)
            val mask = ByteArray(4)
            rng.nextBytes(mask)
            val hdr = ByteArrayOutputStream()
            hdr.write(0x81)
            when {
                payload.size < 126 -> hdr.write(0x80 or payload.size)
                payload.size < 65536 -> {
                    hdr.write(0x80 or 126)
                    hdr.write((payload.size ushr 8) and 0xFF)
                    hdr.write(payload.size and 0xFF)
                }
                else -> {
                    hdr.write(0x80 or 127)
                    for (s in 56 downTo 0 step 8) hdr.write(((payload.size.toLong() ushr s) and 0xFFL).toInt())
                }
            }
            hdr.write(mask)
            for (i in payload.indices) {
                hdr.write((payload[i].toInt() xor mask[i and 3].toInt()) and 0xFF)
            }
            out.write(hdr.toByteArray())
            out.flush()
        }

        fun recvFrame(): Pair<Int, ByteArray> {
            val b1 = inp.read()
            val b2 = inp.read()
            if (b1 < 0 || b2 < 0) throw Exception("انتهى تدفق البيانات")
            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                val ext = readExact(2)
                len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val ext = readExact(8)
                len = 0L
                for (i in 0 until 8) len = (len shl 8) or (ext[i].toLong() and 0xFFL)
            }
            val mask = if (masked) readExact(4) else null
            val payload = readExact(len.toInt())
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }
            if (opcode == 0x09) {
                // Auto-Pong
                val pongMask = ByteArray(4)
                rng.nextBytes(pongMask)
                out.write(0x8A)
                out.write(0x80 or (payload.size and 0x7F))
                out.write(pongMask)
                for (i in payload.indices) out.write((payload[i].toInt() xor pongMask[i and 3].toInt()) and 0xFF)
                out.flush()
                return recvFrame()
            }
            return Pair(opcode, payload)
        }

        fun close() {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    /**
     * Streams live Complex I/Q from a public KiwiSDR station until `isRunning()` returns false
     * or `maxSamples` is reached (if > 0).
     */
    fun streamFromStation(
        host: String,
        port: Int,
        freqKhz: Double,
        maxSamples: Int,
        isRunning: () -> Boolean,
        onChunk: (re: FloatArray, im: FloatArray, sampleRate: Double, sMeterDbm: Double) -> Unit
    ): SdrLiveStats {
        val ts = System.currentTimeMillis() / 1000L
        var ws: MinimalWs? = null
        var lastErr: Exception? = null
        for (path in listOf("/kiwi/$ts/SND", "/$ts/SND")) {
            try {
                ws = MinimalWs(host, port, path)
                break
            } catch (e: Exception) {
                lastErr = e
            }
        }
        val sockWs = ws ?: throw Exception("تعذر الاتصال بـ $host:$port (${lastErr?.message})")

        var sampleRate = 12000.0
        var totalSamples = 0
        var rssiSum = 0.0
        var rssiCnt = 0
        var sqSum = 0.0
        var peakVal = 1e-9
        val magHistory = ArrayList<Float>(16384)
        var serverErr: String? = null

        try {
            sockWs.sendText("SET auth t=kiwi p=#")
            sockWs.sendText(String.format(java.util.Locale.US, "SET mod=iq low_cut=-5000 high_cut=5000 freq=%.2f", freqKhz))
            sockWs.sendText("SET compression=0")
            sockWs.sendText("SET agc=0 hang=0 thresh=-100 slope=6 decay=1000 manGain=55")
            sockWs.sendText("SET ident_user=SpectralBrowser3")
            sockWs.sendText("SET AR OK in=12000 out=44100")

            var lastKa = System.currentTimeMillis()
            while (isRunning() && (maxSamples <= 0 || totalSamples < maxSamples)) {
                val now = System.currentTimeMillis()
                if (now - lastKa >= 4000L) {
                    sockWs.sendText("SET keepalive")
                    lastKa = now
                }
                val (op, pay) = sockWs.recvFrame()
                if (op == 0x08) break
                if (pay.size < 4) continue

                val tag = String(pay, 0, 3, Charsets.US_ASCII)
                if (tag == "MSG") {
                    val msg = String(pay, 4, pay.size - 4, Charsets.UTF_8)
                    if (msg.contains("too_busy") || msg.contains("badp=1")) {
                        serverErr = "المحطة مشغولة أو محمية"
                        break
                    }
                    val srM = Regex("sample_rate=(\\d+\\.?\\d*)").find(msg)
                    if (srM != null) {
                        sampleRate = srM.groupValues[1].toDoubleOrNull() ?: 12000.0
                        sockWs.sendText("SET AR OK in=${sampleRate.toInt()} out=44100")
                    }
                } else if (tag == "SND" && pay.size > 24) {
                    val smeterRaw = ((pay[8].toInt() and 0xFF) shl 8) or (pay[9].toInt() and 0xFF)
                    val dbm = 0.1 * smeterRaw - 127.0
                    rssiSum += dbm
                    rssiCnt++

                    val dataOff = 20 // IQ mode includes 10-byte GPS header
                    val nPairs = (pay.size - dataOff) / 4
                    if (nPairs <= 0) continue
                    val re = FloatArray(nPairs)
                    val im = FloatArray(nPairs)
                    for (i in 0 until nPairs) {
                        val o = dataOff + i * 4
                        val i16 = ((pay[o].toInt() shl 8) or (pay[o + 1].toInt() and 0xFF)).toShort()
                        val q16 = ((pay[o + 2].toInt() shl 8) or (pay[o + 3].toInt() and 0xFF)).toShort()
                        val fr = i16 / 32768.0f
                        val fi = q16 / 32768.0f
                        re[i] = fr; im[i] = fi
                        val m = hypot(fr.toDouble(), fi.toDouble())
                        sqSum += m * m
                        if (m > peakVal) peakVal = m
                        if (magHistory.size < 96000) magHistory.add(m.toFloat())
                    }
                    totalSamples += nPairs
                    onChunk(re, im, sampleRate, dbm)
                }
            }
        } finally {
            sockWs.close()
        }

        if (serverErr != null) throw Exception(serverErr)
        if (totalSamples == 0) throw Exception("لم تصل عينات IQ من $host:$port")

        val rms = Math.sqrt(sqSum / max(1, totalSamples)) + 1e-12
        var qrn = 0
        val qrnThr = 4.5 * rms
        for (m in magHistory) if (m > qrnThr) qrn++
        val avgDbm = if (rssiCnt > 0) rssiSum / rssiCnt else -110.0
        val crest = 20.0 * log10(peakVal / rms)

        return SdrLiveStats("KiwiSDR $host:$port", freqKhz, sampleRate, avgDbm, qrn, crest)
    }

    /**
     * Standard rtl_tcp client (127.0.0.1:14423 for Android USB-OTG RTL-SDR Driver).
     */
    fun streamFromRtlTcp(
        host: String,
        port: Int,
        centerFreqHz: Long,
        sampleRateHz: Int,
        maxSamples: Int,
        isRunning: () -> Boolean,
        onChunk: (re: FloatArray, im: FloatArray, sampleRate: Double, sMeterDbm: Double) -> Unit
    ): SdrLiveStats {
        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), 5000)
        sock.soTimeout = 5000
        val inp = BufferedInputStream(sock.getInputStream(), 32768)
        val out = sock.getOutputStream()

        fun sendCmd(cmd: Int, param: Int) {
            val b = ByteArray(5)
            b[0] = cmd.toByte()
            b[1] = ((param ushr 24) and 0xFF).toByte()
            b[2] = ((param ushr 16) and 0xFF).toByte()
            b[3] = ((param ushr 8) and 0xFF).toByte()
            b[4] = (param and 0xFF).toByte()
            out.write(b)
            out.flush()
        }

        var totalSamples = 0
        var sqSum = 0.0
        var peakVal = 1e-9
        try {
            // Read 12-byte RTL0 dongle header
            val hdr = ByteArray(12)
            var hGot = 0
            while (hGot < 12) {
                val r = inp.read(hdr, hGot, 12 - hGot)
                if (r < 0) throw Exception("انقطع اتصال rtl_tcp")
                hGot += r
            }
            sendCmd(0x02, sampleRateHz)        // Set sample rate
            sendCmd(0x01, centerFreqHz.toInt()) // Set frequency
            sendCmd(0x03, 0)                    // Auto gain

            val raw = ByteArray(4096) // 2048 unsigned 8-bit I/Q pairs
            while (isRunning() && (maxSamples <= 0 || totalSamples < maxSamples)) {
                val got = inp.read(raw, 0, raw.size)
                if (got <= 1) break
                val pairs = got / 2
                val re = FloatArray(pairs)
                val im = FloatArray(pairs)
                var cSq = 0.0
                for (i in 0 until pairs) {
                    val fr = ((raw[i * 2].toInt() and 0xFF) - 127.5f) / 127.5f
                    val fi = ((raw[i * 2 + 1].toInt() and 0xFF) - 127.5f) / 127.5f
                    re[i] = fr; im[i] = fi
                    val m2 = fr * fr + fi * fi
                    cSq += m2
                    val m = Math.sqrt(m2.toDouble())
                    if (m > peakVal) peakVal = m
                }
                sqSum += cSq
                totalSamples += pairs
                val dbFs = 10.0 * log10(cSq / max(1, pairs) + 1e-12)
                onChunk(re, im, sampleRateHz.toDouble(), dbFs)
            }
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
        val rms = Math.sqrt(sqSum / max(1, totalSamples)) + 1e-12
        return SdrLiveStats(
            source = "RTL-SDR rtl_tcp ($host:$port)",
            freqKhz = centerFreqHz / 1000.0,
            sampleRate = sampleRateHz.toDouble(),
            sMeterDbm = 20.0 * log10(rms),
            qrnSpikes = 0,
            crestDb = 20.0 * log10(peakVal / rms)
        )
    }

    /**
     * Computes 32-bar complex spectrum levels from a 256-sample Complex I/Q block for SpectrumView.
     */
    fun computeSpectrumBars32(fft: ComplexFft256, re: FloatArray, im: FloatArray): FloatArray {
        val bars = FloatArray(32) { 0.03f }
        if (re.size < 256) return bars
        val wR = DoubleArray(256)
        val wI = DoubleArray(256)
        for (i in 0 until 256) {
            val hann = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / 255.0))
            wR[i] = re[i] * hann
            wI[i] = im[i] * hann
        }
        fft.fftInPlace(wR, wI)
        // FFT-shifted magnitude across 256 bins -> 8 bins per bar
        for (bar in 0 until 32) {
            var sumM = 0.0
            for (k in 0 until 8) {
                val shiftIdx = (bar * 8 + k + 128) and 255
                sumM += hypot(wR[shiftIdx], wI[shiftIdx])
            }
            val avgM = sumM / 8.0
            val norm = ((20.0 * log10(max(avgM / 128.0, 1e-5)) + 82.0) / 62.0).toFloat()
            bars[bar] = max(0.03f, min(1.0f, norm))
        }
        return bars
    }
}
