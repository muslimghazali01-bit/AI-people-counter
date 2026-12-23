package com.peoplecounter.ai

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

data class DeviceIpInfo(
    val interfaceName: String,
    val ip: String,
    val isTailscale: Boolean
)

data class WebSession(
    val username: String,
    val isAdmin: Boolean
)

/**
 * Lightweight, self-contained multi-threaded HTTP server built directly into the APK.
 * Supports Admin (full control) and optional Penyelia (view & CSV export only) roles,
 * MJPEG live video, live synchronized calibration APIs, and CSV export.
 */
class EmbeddedWebServer(
    private val context: Context,
    private val db: PeopleDatabase,
    private val settingsStore: SettingsStore,
    private val getSettings: () -> CalibrationSettings,
    private val onSettingsUpdated: (CalibrationSettings) -> Unit,
    private val onResetRequested: () -> Unit,
    private val getStatus: () -> EngineStatus,
    private val getLatestJpeg: () -> ByteArray
) {
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    @Volatile
    private var running = false

    val activeVideoViewers = AtomicInteger(0)
    private val validSessions = ConcurrentHashMap<String, WebSession>()
    private val secureRandom = SecureRandom()

    private val loginHtmlTemplate: String by lazy { loadAssetText("web/login.html") }
    private val indexHtmlTemplate: String by lazy { loadAssetText("web/index.html") }
    private val appJsBytes: ByteArray by lazy { loadAssetBytes("web/app.js") }

    @Synchronized
    fun start(port: Int): Boolean {
        if (running) return true
        return try {
            val socket = ServerSocket(port)
            socket.reuseAddress = true
            serverSocket = socket
            executor = Executors.newCachedThreadPool()
            running = true
            executor?.execute { acceptLoop(socket) }
            Log.i(TAG, "Embedded web server listening on port $port")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start web server on port $port", t)
            running = false
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        executor?.shutdownNow()
        executor = null
        activeVideoViewers.set(0)
    }

    fun isRunning(): Boolean = running

    fun invalidateAllSessions() {
        validSessions.clear()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running && !server.isClosed) {
            try {
                val client = server.accept()
                executor?.execute { handleClient(client) }
            } catch (_: Throwable) {
                if (!running) break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 15_000
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(s.getOutputStream())

                val req = parseRequest(input) ?: return
                val path = req.path
                val session = getAuthenticatedSession(req.headers)

                when {
                    path == "/login" && req.method == "GET" -> {
                        val html = renderLoginHtml(error = null)
                        sendBytes(output, 200, "OK", "text/html; charset=utf-8", html.toByteArray())
                    }

                    path == "/login" && req.method == "POST" -> {
                        val form = parseFormUrlEncoded(req.body)
                        val username = (form["username"] ?: "").trim()
                        val password = form["password"] ?: ""
                        val settings = getSettings()

                        val isAdminLogin = constantTimeEquals(username, settings.webUsername) &&
                            constantTimeEquals(password, settings.webPassword)

                        val isViewerLogin = settings.viewerPassword.isNotEmpty() &&
                            constantTimeEquals(username, settings.viewerUsername) &&
                            constantTimeEquals(password, settings.viewerPassword)

                        if (isAdminLogin || isViewerLogin) {
                            val token = generateSessionToken()
                            validSessions[token] = WebSession(username = username, isAdmin = isAdminLogin)
                            val nextPath = sanitizeNextPath(req.query["next"])
                            sendRedirect(
                                output,
                                nextPath,
                                extraHeader = "Set-Cookie: pc_session=$token; Path=/; HttpOnly; SameSite=Lax"
                            )
                        } else {
                            val html = renderLoginHtml("Nama pengguna atau kata laluan tidak sah.")
                            sendBytes(output, 200, "OK", "text/html; charset=utf-8", html.toByteArray())
                        }
                    }

                    path == "/logout" -> {
                        extractSessionToken(req.headers)?.let { validSessions.remove(it) }
                        sendRedirect(
                            output,
                            "/login",
                            extraHeader = "Set-Cookie: pc_session=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax"
                        )
                    }

                    session == null -> {
                        if (path.startsWith("/api/")) {
                            sendJson(output, 401, """{"error":"Unauthorized"}""")
                        } else {
                            sendRedirect(output, "/login?next=$path")
                        }
                    }

                    path == "/" && req.method == "GET" -> {
                        val html = renderIndexHtml(session, getSettings())
                        sendBytes(output, 200, "OK", "text/html; charset=utf-8", html.toByteArray())
                    }

                    path == "/static/app.js" && req.method == "GET" -> {
                        sendBytes(output, 200, "OK", "application/javascript; charset=utf-8", appJsBytes)
                    }

                    path == "/video" && req.method == "GET" -> {
                        s.soTimeout = 0
                        streamMjpeg(output)
                    }

                    path == "/api/dashboard" && req.method == "GET" -> {
                        val dateStr = req.query["date"]?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
                            ?: db.todayDateStr()
                        sendJson(output, 200, buildDashboardJson(dateStr, session))
                    }

                    path == "/api/settings" && req.method == "GET" -> {
                        sendJson(output, 200, settingsToJson(getSettings()).toString())
                    }

                    path == "/api/settings" && req.method == "POST" -> {
                        if (!session.isAdmin) {
                            sendJson(output, 403, """{"error":"Mod Penyelia tidak dibenarkan ubah tetapan."}""")
                        } else {
                            val updated = applyJsonSettingsUpdate(req.body)
                            val resp = JSONObject().apply {
                                put("ok", true)
                                put("settings", settingsToJson(updated))
                            }
                            sendJson(output, 200, resp.toString())
                        }
                    }

                    path == "/api/reset" && req.method == "POST" -> {
                        if (!session.isAdmin) {
                            sendJson(output, 403, """{"error":"Mod Penyelia tidak dibenarkan reset data."}""")
                        } else {
                            onResetRequested()
                            sendJson(output, 200, """{"ok":true,"message":"Semua kiraan manusia telah ditetapkan semula."}""")
                        }
                    }

                    path == "/export/csv" && req.method == "GET" -> {
                        val dateFilter = req.query["date"]?.takeIf { it.matches(Regex("\\d{4}-\\d{2}-\\d{2}")) }
                        val csv = db.buildCsv(dateFilter)
                        val suffix = dateFilter ?: SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                        sendBytes(
                            output,
                            200,
                            "OK",
                            "text/csv; charset=utf-8",
                            csv.toByteArray(StandardCharsets.UTF_8),
                            extraHeader = "Content-Disposition: attachment; filename=laporan_manusia_$suffix.csv"
                        )
                    }

                    else -> {
                        sendBytes(output, 404, "Not Found", "text/plain; charset=utf-8", "Not Found".toByteArray())
                    }
                }
            } catch (_: Throwable) {
                // Client disconnected or malformed request
            }
        }
    }

    private fun streamMjpeg(output: OutputStream) {
        activeVideoViewers.incrementAndGet()
        try {
            val header = (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(StandardCharsets.US_ASCII)
            output.write(header)
            output.flush()

            while (running) {
                val frame = getLatestJpeg()
                if (frame.isNotEmpty()) {
                    val partHeader = (
                        "--frame\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame.size}\r\n\r\n"
                        ).toByteArray(StandardCharsets.US_ASCII)
                    output.write(partHeader)
                    output.write(frame)
                    output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                    output.flush()
                }
                Thread.sleep(90)
            }
        } catch (_: Throwable) {
            // Viewer closed stream
        } finally {
            activeVideoViewers.decrementAndGet()
        }
    }

    private fun buildDashboardJson(dateStr: String, session: WebSession): String {
        val counts = db.getCounts(dateStr)
        val hourly = db.getHourlyBreakdown(dateStr)
        val recent = db.getRecentEvents(10)
        val status = getStatus()
        val settings = getSettings()

        val countsJson = JSONObject().apply {
            put(DirectionTypes.MASUK, counts.masuk)
            put(DirectionTypes.KELUAR, counts.keluar)
            put("occupancy", counts.occupancy)
            put("total", counts.total)
        }

        val seriesJson = JSONObject().apply {
            put(DirectionTypes.MASUK, JSONArray(hourly.masuk.toList()))
            put(DirectionTypes.KELUAR, JSONArray(hourly.keluar.toList()))
        }

        val hourlyJson = JSONObject().apply {
            put("date", hourly.date)
            put("labels", JSONArray(hourly.labels))
            put("series", seriesJson)
        }

        val recentJson = JSONArray()
        for (ev in recent) {
            recentJson.put(
                JSONObject().apply {
                    put("id", ev.id)
                    put("timestamp", ev.timestamp)
                    put("direction", ev.direction)
                    put("confidence", ev.confidence.toDouble())
                }
            )
        }

        val statusJson = JSONObject().apply {
            put("fps", (status.fps * 10f).toInt() / 10.0)
            put("camera_connected", status.cameraConnected)
            put("backend", status.backend)
            put("active_people", status.activePeople)
            put("resolution", status.resolution)
        }

        return JSONObject().apply {
            put("counts", countsJson)
            put("hourly", hourlyJson)
            put("recent", recentJson)
            put("status", statusJson)
            put("settings", settingsToJson(settings))
            put("role", if (session.isAdmin) "admin" else "viewer")
        }.toString()
    }

    private fun settingsToJson(s: CalibrationSettings): JSONObject = JSONObject().apply {
        put("line_orientation", s.lineOrientation)
        put("line_pos_pct", s.linePosPct)
        put("invert_direction", s.invertDirection)
        put("roi_top_pct", s.roiTopPct)
        put("roi_bottom_pct", s.roiBottomPct)
        put("roi_left_pct", s.roiLeftPct)
        put("roi_right_pct", s.roiRightPct)
        put("show_boxes", s.showBoxes)
        put("show_roi", s.showRoi)
        put("confidence_threshold", s.confidenceThreshold.toDouble())
        put("camera_zoom", s.cameraZoom.toDouble())
        put("max_capacity", s.maxCapacity)
    }

    private fun applyJsonSettingsUpdate(body: String): CalibrationSettings {
        val current = getSettings()
        val json = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return current
        }
        var updated = current
        if (json.has("line_orientation")) {
            updated = updated.copy(lineOrientation = json.optString("line_orientation", updated.lineOrientation))
        }
        if (json.has("line_pos_pct")) {
            updated = updated.copy(linePosPct = json.optInt("line_pos_pct", updated.linePosPct))
        }
        if (json.has("invert_direction")) {
            updated = updated.copy(invertDirection = json.optBoolean("invert_direction", updated.invertDirection))
        }
        if (json.has("roi_top_pct")) updated = updated.withRoiTop(json.optInt("roi_top_pct", updated.roiTopPct))
        if (json.has("roi_bottom_pct")) updated = updated.withRoiBottom(json.optInt("roi_bottom_pct", updated.roiBottomPct))
        if (json.has("roi_left_pct")) updated = updated.withRoiLeft(json.optInt("roi_left_pct", updated.roiLeftPct))
        if (json.has("roi_right_pct")) updated = updated.withRoiRight(json.optInt("roi_right_pct", updated.roiRightPct))
        if (json.has("show_boxes")) updated = updated.copy(showBoxes = json.optBoolean("show_boxes", updated.showBoxes))
        if (json.has("show_roi")) updated = updated.copy(showRoi = json.optBoolean("show_roi", updated.showRoi))
        if (json.has("confidence_threshold")) {
            updated = updated.copy(
                confidenceThreshold = json.optDouble("confidence_threshold", updated.confidenceThreshold.toDouble()).toFloat()
            )
        }
        if (json.has("camera_zoom")) {
            updated = updated.copy(
                cameraZoom = json.optDouble("camera_zoom", updated.cameraZoom.toDouble()).toFloat()
            )
        }
        if (json.has("max_capacity")) {
            updated = updated.copy(maxCapacity = json.optInt("max_capacity", updated.maxCapacity))
        }

        val saved = settingsStore.save(updated.sanitized())
        onSettingsUpdated(saved)
        return saved
    }

    private fun renderLoginHtml(error: String?): String {
        val errBlock = if (error != null) """<div class="error">$error</div>""" else ""
        return loginHtmlTemplate.replace("{{ERROR_BLOCK}}", errBlock)
    }

    private fun renderIndexHtml(session: WebSession, s: CalibrationSettings): String {
        val roleLabel = if (session.isAdmin) session.username else "${session.username} (Penyelia)"
        val gridClass = if (session.isAdmin) "content-grid" else "content-grid viewer-only"
        val calibrationDisplay = if (session.isAdmin) "" else "display:none;"

        return indexHtmlTemplate
            .replace("{{USERNAME}}", escapeHtml(roleLabel))
            .replace("{{CONTENT_GRID_CLASS}}", gridClass)
            .replace("{{CALIBRATION_STYLE}}", calibrationDisplay)
            .replace("{{IS_ADMIN}}", if (session.isAdmin) "true" else "false")
            .replace("{{ORIENT_H_SELECTED}}", if (s.lineOrientation == "horizontal") "selected" else "")
            .replace("{{ORIENT_V_SELECTED}}", if (s.lineOrientation == "vertical") "selected" else "")
            .replace("{{LINE_POS_PCT}}", s.linePosPct.toString())
            .replace("{{ROI_TOP_PCT}}", s.roiTopPct.toString())
            .replace("{{ROI_BOTTOM_PCT}}", s.roiBottomPct.toString())
            .replace("{{ROI_LEFT_PCT}}", s.roiLeftPct.toString())
            .replace("{{ROI_RIGHT_PCT}}", s.roiRightPct.toString())
            .replace("{{CONF_PCT}}", (s.confidenceThreshold * 100).toInt().toString())
            .replace("{{MAX_CAPACITY}}", s.maxCapacity.toString())
            .replace("{{INVERT_CHECKED}}", if (s.invertDirection) "checked" else "")
            .replace("{{SHOW_BOXES_CHECKED}}", if (s.showBoxes) "checked" else "")
            .replace("{{SHOW_ROI_CHECKED}}", if (s.showRoi) "checked" else "")
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String
    )

    private fun parseRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readLineAscii(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null

        val method = parts[0].uppercase(Locale.US)
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val query = parseFormUrlEncoded(queryStr)

        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLineAscii(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase(Locale.US)
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var total = 0
            while (total < contentLength) {
                val read = input.read(buf, total, contentLength - total)
                if (read < 0) break
                total += read
            }
            String(buf, 0, total, StandardCharsets.UTF_8)
        } else ""

        return HttpRequest(method, path, query, headers, body)
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var b = input.read()
        if (b == -1) return null
        while (b != -1 && b != '\n'.code) {
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) break
            b = input.read()
        }
        return baos.toString("UTF-8")
    }

    private fun parseFormUrlEncoded(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in raw.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                result[k] = v
            }
        }
        return result
    }

    private fun extractSessionToken(headers: Map<String, String>): String? {
        val cookieHeader = headers["cookie"] ?: return null
        for (part in cookieHeader.split(";")) {
            val trimmed = part.trim()
            if (trimmed.startsWith("pc_session=")) {
                return trimmed.removePrefix("pc_session=").trim()
            }
        }
        return null
    }

    private fun getAuthenticatedSession(headers: Map<String, String>): WebSession? {
        val token = extractSessionToken(headers) ?: return null
        return validSessions[token]
    }

    private fun generateSessionToken(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun sanitizeNextPath(raw: String?): String {
        if (raw.isNullOrBlank() || !raw.startsWith("/") || raw.startsWith("//")) return "/"
        return raw
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun sendJson(output: OutputStream, status: Int, json: String) {
        val reason = when (status) {
            200 -> "OK"
            403 -> "Forbidden"
            else -> "Unauthorized"
        }
        sendBytes(output, status, reason, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendRedirect(output: OutputStream, location: String, extraHeader: String? = null) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 302 Found\r\n")
        sb.append("Location: ").append(location).append("\r\n")
        if (extraHeader != null) sb.append(extraHeader).append("\r\n")
        sb.append("Content-Length: 0\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        output.flush()
    }

    private fun sendBytes(
        output: OutputStream,
        status: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extraHeader: String? = null
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Cache-Control: no-cache\r\n")
        if (extraHeader != null) sb.append(extraHeader).append("\r\n")
        sb.append("Connection: close\r\n\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    private fun loadAssetText(path: String): String {
        return context.assets.open(path).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }

    private fun loadAssetBytes(path: String): ByteArray {
        return context.assets.open(path).use { it.readBytes() }
    }

    companion object {
        private const val TAG = "EmbeddedWebServer"

        fun getDeviceIps(): List<DeviceIpInfo> {
            val result = mutableListOf<DeviceIpInfo>()
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            val isTailscale = isTailscaleCgnat(ip) || nif.name.startsWith("tun")
                            result.add(DeviceIpInfo(nif.name, ip, isTailscale))
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            return result.sortedByDescending { it.isTailscale }
        }

        private fun isTailscaleCgnat(ip: String): Boolean {
            val parts = ip.split(".")
            if (parts.size != 4) return false
            val first = parts[0].toIntOrNull() ?: return false
            val second = parts[1].toIntOrNull() ?: return false
            return first == 100 && second in 64..127
        }
    }
}
