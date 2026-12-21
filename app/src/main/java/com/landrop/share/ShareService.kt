package com.landrop.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.ContentValues
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ShareService : Service() {
    companion object {
        const val PORT = 8080
        const val ACTION_START = "com.landrop.share.START"
        const val ACTION_STOP = "com.landrop.share.STOP"
        const val ACTION_APPROVE_CONNECTION = "com.landrop.share.APPROVE_CONNECTION"
        const val ACTION_REJECT_CONNECTION = "com.landrop.share.REJECT_CONNECTION"
        const val ACTION_APPROVE_TRANSFER = "com.landrop.share.APPROVE_TRANSFER"
        const val ACTION_REJECT_TRANSFER = "com.landrop.share.REJECT_TRANSFER"
        const val EXTRA_PATHS = "paths"
        const val EXTRA_NAMES = "names"
        const val EXTRA_REQUEST_ID = "request_id"
        const val EXTRA_TRANSFER_ID = "transfer_id"
        const val ACTION_CONNECTION_REQUEST_EVENT = "com.landrop.share.CONNECTION_REQUEST_EVENT"
        const val ACTION_TRANSFER_REQUEST_EVENT = "com.landrop.share.TRANSFER_REQUEST_EVENT"
        const val PREFS_NAME = "landrop_preferences"
        const val PREF_RECEIVE_MODE = "receive_mode"
        const val RECEIVE_MANUAL = "manual"
        const val RECEIVE_AUTOMATIC = "automatic"
        private const val SHARE_CHANNEL_ID = "landrop_share"
        private const val REQUEST_CHANNEL_ID = "landrop_requests"
        private const val NOTIF_ID = 42
        private const val CONNECTION_TTL_MS = 2 * 60 * 1000L
        private const val SESSION_TTL_MS = 30 * 60 * 1000L
        private const val MAX_UPLOAD_BYTES = 2L * 1024L * 1024L * 1024L

        fun getLocalIpAddress(context: Context): String {
            try {
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                for (intf in interfaces) for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val value = addr.hostAddress ?: continue
                        if (value.startsWith("192.168.") || value.startsWith("10.") || value.startsWith("172.")) return value
                    }
                }
            } catch (_: Exception) {}
            try {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val ip = wm.connectionInfo.ipAddress
                if (ip != 0) return String.format("%d.%d.%d.%d", ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
            } catch (_: Exception) {}
            return "0.0.0.0"
        }
    }

    private data class ConnectionRequest(
        val id: String,
        val peer: String,
        val peerIp: String,
        val createdAt: Long,
        @Volatile var state: String = "pending",
        @Volatile var token: String? = null
    )
    private data class SessionGrant(val peerIp: String, val expiresAt: Long)

    private data class TransferDecision(
        val id: String,
        val peer: String,
        val fileName: String,
        val size: Long,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var approved: Boolean = false
    )

    private val requests = ConcurrentHashMap<String, ConnectionRequest>()
    private val sessions = ConcurrentHashMap<String, SessionGrant>()
    private val transferDecisions = ConcurrentHashMap<String, TransferDecision>()
    private val lastRequestByIp = ConcurrentHashMap<String, Long>()
    private var server: FileServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val paths = intent.getStringArrayListExtra(EXTRA_PATHS) ?: arrayListOf()
                val names = intent.getStringArrayListExtra(EXTRA_NAMES) ?: arrayListOf()
                startForeground(NOTIF_ID, buildSharingNotification())
                startServer(paths, names)
            }
            ACTION_STOP -> {
                stopServer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_APPROVE_CONNECTION -> approveConnection(intent.getStringExtra(EXTRA_REQUEST_ID))
            ACTION_REJECT_CONNECTION -> rejectConnection(intent.getStringExtra(EXTRA_REQUEST_ID))
            ACTION_APPROVE_TRANSFER -> decideTransfer(intent.getStringExtra(EXTRA_TRANSFER_ID), true)
            ACTION_REJECT_TRANSFER -> decideTransfer(intent.getStringExtra(EXTRA_TRANSFER_ID), false)
        }
        return START_STICKY
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(SHARE_CHANNEL_ID, "LanDrop sharing", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(REQUEST_CHANNEL_ID, "LanDrop connection and transfer requests", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Approve devices and incoming file transfers"
            })
        }
    }

    private fun startServer(paths: List<String>, names: List<String>) {
        stopServer()
        val files = paths.mapIndexed { index, path -> names.getOrElse(index) { File(path).name } to File(path) }
            .filter { it.second.isFile && it.second.canRead() }
        server = FileServer(PORT, files)
        try { server?.start() } catch (error: Exception) { error.printStackTrace(); stopSelf() }
    }

    private fun stopServer() {
        try { server?.stop() } catch (_: Exception) {}
        server = null
        val notificationManager = getSystemService(NotificationManager::class.java)
        requests.keys.forEach { notificationManager.cancel(it.hashCode()) }
        transferDecisions.keys.forEach { notificationManager.cancel(it.hashCode()) }
        requests.clear()
        sessions.clear()
        lastRequestByIp.clear()
        transferDecisions.values.forEach { it.latch.countDown() }
        transferDecisions.clear()
    }

    private fun buildSharingNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, SHARE_CHANNEL_ID)
            .setContentTitle("LanDrop is ready")
            .setContentText("Waiting for approved devices to connect")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun serviceAction(action: String, extra: String, value: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, ShareService::class.java).setAction(action).putExtra(extra, value)
        return PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notifyConnectionRequest(request: ConnectionRequest) {
        val id = request.id.hashCode()
        val notification = NotificationCompat.Builder(this, REQUEST_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("LanDrop connection request")
            .setContentText("${request.peer} wants to connect. Review before allowing access.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${request.peer} wants to connect to your LanDrop session. Approve only if you recognize this device."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(CONNECTION_TTL_MS)
            .setAutoCancel(false)
            .addAction(android.R.drawable.checkbox_on_background, "Approve", serviceAction(ACTION_APPROVE_CONNECTION, EXTRA_REQUEST_ID, request.id, id * 2))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Reject", serviceAction(ACTION_REJECT_CONNECTION, EXTRA_REQUEST_ID, request.id, id * 2 + 1))
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notification)
        sendBroadcast(Intent(ACTION_CONNECTION_REQUEST_EVENT).setPackage(packageName)
            .putExtra(EXTRA_REQUEST_ID, request.id).putExtra("peer", request.peer))
    }

    private fun notifyTransferRequest(decision: TransferDecision) {
        val id = decision.id.hashCode()
        val notification = NotificationCompat.Builder(this, REQUEST_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Approve incoming file?")
            .setContentText("${decision.fileName} · ${formatSize(decision.size)} from ${decision.peer}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${decision.peer} wants to send ${decision.fileName} (${formatSize(decision.size)}). The file will be saved only after approval."))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(90_000L)
            .setAutoCancel(false)
            .addAction(android.R.drawable.checkbox_on_background, "Accept", serviceAction(ACTION_APPROVE_TRANSFER, EXTRA_TRANSFER_ID, decision.id, id * 2))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Reject", serviceAction(ACTION_REJECT_TRANSFER, EXTRA_TRANSFER_ID, decision.id, id * 2 + 1))
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notification)
        sendBroadcast(Intent(ACTION_TRANSFER_REQUEST_EVENT).setPackage(packageName)
            .putExtra(EXTRA_TRANSFER_ID, decision.id).putExtra("peer", decision.peer)
            .putExtra("file_name", decision.fileName).putExtra("file_size", decision.size))
    }

    private fun approveConnection(id: String?) {
        val request = id?.let { requests[it] } ?: return
        if (request.state != "pending" || System.currentTimeMillis() - request.createdAt > CONNECTION_TTL_MS) {
            request.state = "expired"; return
        }
        val token = UUID.randomUUID().toString() + UUID.randomUUID().toString().replace("-", "")
        request.token = token
        request.state = "approved"
        sessions[token] = SessionGrant(request.peerIp, System.currentTimeMillis() + SESSION_TTL_MS)
        getSystemService(NotificationManager::class.java).cancel(request.id.hashCode())
    }

    private fun rejectConnection(id: String?) {
        val request = id?.let { requests[it] } ?: return
        request.state = "rejected"
        getSystemService(NotificationManager::class.java).cancel(request.id.hashCode())
    }

    private fun decideTransfer(id: String?, accepted: Boolean) {
        val decision = id?.let { transferDecisions[it] } ?: return
        decision.approved = accepted
        decision.latch.countDown()
        getSystemService(NotificationManager::class.java).cancel(decision.id.hashCode())
    }

    private fun sessionToken(session: NanoHTTPD.IHTTPSession): String? {
        val cookieHeader = session.headers["cookie"] ?: return null
        return cookieHeader.split(';').asSequence().map { it.trim() }
            .firstOrNull { it.startsWith("landrop_session=") }
            ?.substringAfter("landrop_session=")
    }

    private fun isValidSession(token: String?, peerIp: String?): Boolean {
        if (token.isNullOrBlank() || peerIp.isNullOrBlank()) return false
        val grant = sessions[token] ?: return false
        if (System.currentTimeMillis() > grant.expiresAt) { sessions.remove(token); return false }
        return grant.peerIp == peerIp
    }

    private fun receiveDirectory(): File {
        val parent = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
        return File(parent, "LanDrop/Received").apply { mkdirs() }
    }

    private fun saveReceivedFile(temp: File, displayName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relativePath = Environment.DIRECTORY_DOWNLOADS + "/LanDrop/Received"
            val extension = displayName.substringAfterLast('.', "").lowercase()
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create the LanDrop receive file")
            try {
                contentResolver.openOutputStream(uri, "w")?.use { output -> temp.inputStream().use { it.copyTo(output) } }
                    ?: throw IllegalStateException("Could not write the received file")
                val ready = ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }
                contentResolver.update(uri, ready, null, null)
                return displayName
            } catch (error: Exception) {
                contentResolver.delete(uri, null, null)
                throw error
            }
        }
        val destination = uniqueDestination(receiveDirectory(), displayName)
        temp.copyTo(destination, overwrite = false)
        return destination.name
    }

    private fun safeFileName(input: String): String {
        val name = input.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001F]"), "_")
            .replace(Regex("[<>:\"|?*]"), "_").trim().take(150)
        return if (name.isBlank() || name == "." || name == "..") "received_file" else name
    }

    private fun uniqueDestination(directory: File, name: String): File {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val extension = name.substring(dot)
        var candidate = File(directory, name)
        var number = 1
        while (candidate.exists()) { candidate = File(directory, "${base} (${number})${extension}"); number++ }
        return candidate
    }

    private fun jsonQuote(value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
        return "\"${escaped}\""
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes} B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    }

    override fun onDestroy() { stopServer(); super.onDestroy() }

    private inner class FileServer(port: Int, private val sharedFiles: List<Pair<String, File>>) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri.trimEnd('/').ifEmpty { "/" }
            return try {
                when {
                    uri == "/" && session.method.name == "GET" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", browserPage())
                    uri == "/api/request" && session.method.name == "POST" -> requestConnection(session)
                    uri == "/api/status" && session.method.name == "GET" -> connectionStatus(session)
                    uri == "/api/files" && session.method.name == "GET" -> listSharedFiles(session)
                    uri.startsWith("/download/") && session.method.name == "GET" -> downloadFile(session, uri)
                    uri == "/api/upload" && session.method.name == "POST" -> uploadFile(session)
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found")
                }
            } catch (_: Exception) {
                newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Request could not be processed")
            }
        }

        private fun requestConnection(session: IHTTPSession): Response {
            val ip = session.remoteIpAddress ?: "Unknown device"
            val now = System.currentTimeMillis()
            if (now - (lastRequestByIp[ip] ?: 0L) < 8_000L) {
                val existing = requests.values.firstOrNull { it.peerIp == ip && it.state == "pending" }
                return if (existing != null) jsonResponse(Response.Status.OK, "{\"state\":\"pending\",\"requestId\":${jsonQuote(existing.id)}}")
                else jsonResponse(Response.Status.OK, "{\"state\":\"busy\",\"message\":\"A request was recently submitted from this device.\"}")
            }
            lastRequestByIp[ip] = now
            requests.entries.removeIf { now - it.value.createdAt > CONNECTION_TTL_MS * 2 }
            if (requests.size >= 20) return jsonResponse(Response.Status.BAD_REQUEST, "{\"state\":\"busy\",\"message\":\"Too many pending requests.\"}")
            val agent = session.headers["user-agent"]?.take(70)?.replace(Regex("[\\r\\n]"), " ") ?: "Browser"
            val request = ConnectionRequest(UUID.randomUUID().toString(), "$agent · $ip", ip, now)
            requests[request.id] = request
            notifyConnectionRequest(request)
            return jsonResponse(Response.Status.OK, "{\"state\":\"pending\",\"requestId\":${jsonQuote(request.id)}}")
        }

        private fun connectionStatus(session: IHTTPSession): Response {
            val id = session.parms["id"] ?: return jsonResponse(Response.Status.BAD_REQUEST, "{\"state\":\"invalid\"}")
            val request = requests[id] ?: return jsonResponse(Response.Status.NOT_FOUND, "{\"state\":\"expired\"}")
            if (request.state == "pending" && System.currentTimeMillis() - request.createdAt > CONNECTION_TTL_MS) {
                request.state = "expired"
                getSystemService(NotificationManager::class.java).cancel(request.id.hashCode())
            }
            val response = jsonResponse(Response.Status.OK, "{\"state\":${jsonQuote(request.state)}}")
            if (request.state == "approved" && request.token != null) {
                response.addHeader("Set-Cookie", "landrop_session=${request.token}; HttpOnly; SameSite=Strict; Path=/; Max-Age=1800")
            }
            return response
        }

        private fun listSharedFiles(session: IHTTPSession): Response {
            val token = sessionToken(session)
            if (!isValidSession(token, session.remoteIpAddress)) return forbidden()
            val json = sharedFiles.filter { it.second.isFile && it.second.canRead() }.joinToString(prefix = "[", postfix = "]") { (name, file) ->
                "{\"name\":${jsonQuote(name)},\"size\":${file.length()},\"url\":${jsonQuote("/download/" + URLEncoder.encode(name, "UTF-8"))}}"
            }
            return jsonResponse(Response.Status.OK, json)
        }

        private fun downloadFile(session: IHTTPSession, uri: String): Response {
            val token = sessionToken(session)
            if (!isValidSession(token, session.remoteIpAddress)) return forbidden()
            val encodedName = uri.removePrefix("/download/")
            val name = try { URLDecoder.decode(encodedName, "UTF-8") } catch (_: Exception) { encodedName }
            val pair = sharedFiles.find { it.first == name && it.second.isFile && it.second.canRead() }
                ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "File not found")
            val response = newFixedLengthResponse(Response.Status.OK, "application/octet-stream", FileInputStream(pair.second), pair.second.length())
            response.addHeader("Content-Disposition", "attachment; filename*=UTF-8''${URLEncoder.encode(pair.first, "UTF-8")}")
            response.addHeader("Cache-Control", "no-store")
            return response
        }

        private fun uploadFile(session: IHTTPSession): Response {
            val token = sessionToken(session)
            if (!isValidSession(token, session.remoteIpAddress)) return forbidden()
            val tempFiles = HashMap<String, String>()
            session.parseBody(tempFiles)
            val tempPath = tempFiles["file"] ?: return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"No file was received.\"}")
            val temp = File(tempPath)
            try {
                if (!temp.isFile || temp.length() > MAX_UPLOAD_BYTES) return jsonResponse(Response.Status.BAD_REQUEST, "{\"ok\":false,\"error\":\"File is too large or invalid.\"}")
                val name = safeFileName(session.parms["file"] ?: temp.name)
                val peer = session.remoteIpAddress ?: "Connected device"
                if (getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(PREF_RECEIVE_MODE, RECEIVE_MANUAL) != RECEIVE_AUTOMATIC) {
                    val decision = TransferDecision(UUID.randomUUID().toString(), peer, name, temp.length())
                    transferDecisions[decision.id] = decision
                    notifyTransferRequest(decision)
                    val accepted = try { decision.latch.await(90, TimeUnit.SECONDS) && decision.approved }
                    finally {
                        transferDecisions.remove(decision.id)
                        getSystemService(NotificationManager::class.java).cancel(decision.id.hashCode())
                    }
                    if (!accepted) return jsonResponse(Response.Status.FORBIDDEN, "{\"ok\":false,\"error\":\"Transfer was rejected or timed out.\"}")
                }
                val savedName = saveReceivedFile(temp, name)
                return jsonResponse(Response.Status.OK, "{\"ok\":true,\"name\":${jsonQuote(savedName)},\"size\":${temp.length()}}")
            } finally { temp.delete() }
        }

        private fun forbidden(): Response = jsonResponse(Response.Status.FORBIDDEN, "{\"error\":\"Connection approval required or session expired.\"}")
        private fun jsonResponse(status: Response.Status, body: String): Response = newFixedLengthResponse(status, "application/json; charset=utf-8", body).also { it.addHeader("Cache-Control", "no-store") }

        private fun browserPage(): String = """
<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LanDrop</title><style>
:root{color-scheme:dark}*{box-sizing:border-box}body{font-family:system-ui,Arial;background:#10111b;color:#f6f4ff;margin:0;padding:24px}
main{max-width:760px;margin:40px auto;background:#1b1c2b;border:1px solid #34334c;border-radius:22px;padding:26px}
h1{margin:0;color:#a78bfa;font-size:30px}.muted{color:#a5a4b8}.panel{background:#242538;border-radius:14px;padding:18px;margin:18px 0}
button,.action{border:0;border-radius:12px;padding:12px 18px;background:#7c3aed;color:white;font-weight:700;cursor:pointer}
button:disabled{opacity:.55;cursor:wait}input{max-width:100%}.file{display:flex;justify-content:space-between;align-items:center;gap:12px;border-bottom:1px solid #3a3a50;padding:13px 0}
.file:last-child{border:0}.file a{color:#c4b5fd}.status{min-height:24px;color:#c4b5fd}#files{display:none}
</style></head><body><main><h1>LanDrop</h1>
<p class="muted">Two-way file sharing on your local Wi-Fi. A connection must be approved on the phone before files are accessible.</p>
<section id="connect" class="panel"><h2>Connect to this phone</h2><p class="muted">Tap below, then approve the connection request from the LanDrop notification on your phone.</p><button id="connectBtn">Request connection</button><p id="status" class="status" role="status"></p></section>
<section id="files" class="panel"><h2>Files on this phone</h2><p class="muted">Select a file to download to this device.</p><div id="fileList"></div>
<h2>Send files to this phone</h2><p class="muted">Incoming transfers follow the phone's Automatic or Manual receiving setting.</p>
<input id="uploadInput" type="file" multiple><p><button id="uploadBtn">Send selected files</button></p><p id="uploadStatus" class="status" role="status"></p></section>
</main><script>
const statusEl=document.getElementById('status');const connectBtn=document.getElementById('connectBtn');
connectBtn.onclick=async()=>{connectBtn.disabled=true;statusEl.textContent='Sending connection request…';
try{const response=await fetch('/api/request',{method:'POST'});const data=await response.json();
if(!data.requestId){statusEl.textContent=data.message||'Could not request access.';connectBtn.disabled=false;return;}
statusEl.textContent='Request sent. Approve it in the LanDrop notification on your phone.';
for(let i=0;i<120;i++){await new Promise(r=>setTimeout(r,1000));const check=await fetch('/api/status?id='+encodeURIComponent(data.requestId),{cache:'no-store'});const state=await check.json();
if(state.state==='approved'){statusEl.textContent='Connected. You can now send and receive files.';document.getElementById('files').style.display='block';await loadFiles();return;}
if(state.state==='rejected'||state.state==='expired'){statusEl.textContent=state.state==='rejected'?'Connection rejected on the phone.':'Request expired. Try again.';connectBtn.disabled=false;return;}}
statusEl.textContent='No response yet. Please try again.';connectBtn.disabled=false;
}catch(e){statusEl.textContent='Connection error. Check that both devices are on the same Wi-Fi.';connectBtn.disabled=false;}};
async function loadFiles(){const box=document.getElementById('fileList');box.textContent='Loading…';
try{const response=await fetch('/api/files',{cache:'no-store'});if(!response.ok)throw new Error('Session expired');const items=await response.json();box.textContent='';
if(!items.length){box.textContent='No files currently selected for sharing.';return;}
items.forEach(item=>{const row=document.createElement('div');row.className='file';const name=document.createElement('span');name.textContent=item.name+' · '+item.size+' bytes';const link=document.createElement('a');link.textContent='Download';link.href=item.url;row.append(name,link);box.appendChild(row);});
}catch(e){box.textContent=e.message||'Could not load files.';}}
function uploadFile(file,out){return new Promise((resolve,reject)=>{const xhr=new XMLHttpRequest();xhr.open('POST','/api/upload');xhr.upload.onprogress=e=>{if(e.lengthComputable)out.textContent='Uploading '+file.name+': '+Math.round(e.loaded/e.total*100)+'%';};xhr.upload.onload=()=>{out.textContent='File sent. Waiting for approval on the phone if Manual mode is enabled…';};xhr.onload=()=>{let result={};try{result=JSON.parse(xhr.responseText);}catch(e){}if(xhr.status>=200&&xhr.status<300&&result.ok)resolve(result);else reject(new Error(result.error||'Upload failed for '+file.name));};xhr.onerror=()=>reject(new Error('Network error while sending '+file.name));xhr.onabort=()=>reject(new Error('Upload cancelled for '+file.name));const data=new FormData();data.append('file',file,file.name);xhr.send(data);});}
document.getElementById('uploadBtn').onclick=async()=>{const input=document.getElementById('uploadInput');const chosen=Array.from(input.files||[]);const out=document.getElementById('uploadStatus');if(!chosen.length){out.textContent='Choose one or more files first.';return;}
const button=document.getElementById('uploadBtn');button.disabled=true;
try{for(let i=0;i<chosen.length;i++){const file=chosen[i];out.textContent='Preparing '+file.name+' ('+(i+1)+' of '+chosen.length+')…';const result=await uploadFile(file,out);out.textContent='Received '+result.name+' successfully.';}
input.value='';}catch(e){out.textContent=e.message||'Upload failed.';}finally{button.disabled=false;}};
</script></body></html>
        """.trimIndent()
    }
}