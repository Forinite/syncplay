package com.example.syncplay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * SyncPlay: one phone in a group sends an audio file; every phone gets it, confirms, and then
 * all of them play it at the same moment (at least 10 s after everyone has confirmed).
 *
 * Network: same idea as the Multilinked app. Phones link through Nearby Connections, and two
 * phones in the same group never link, so the group is always a TREE (no loops).
 *
 * Flow (all control packets are small text packets "TYPE|field|field..."):
 *   1. META + file   : the sender gives the file to its neighbours; each phone verifies it
 *                      (SHA-256) and passes it on to its other neighbours (store and forward).
 *   2. ACK           : a phone confirms to its parent once IT and everything below it has the
 *                      file. The sender is told when the whole tree has confirmed.
 *   3. START         : sender picks playAt = now + 10 s and floods it. Every hop converts the
 *                      time into its neighbour's clock using the clock offset it measured
 *                      with that neighbour (PING/PONG), so phones never need the same clock.
 */
class MainActivity : Activity() {

    private val serviceId = "com.example.syncplay"
    private val myId = UUID.randomUUID().toString().take(6)
    private var groupId = myId
    private lateinit var client: ConnectionsClient
    private val handler = Handler(Looper.getMainLooper())

    private val neighbors = HashMap<String, String>()        // endpointId -> name
    private val idOf = HashMap<String, String>()             // endpointId -> device id
    private val pending = HashMap<String, String>()
    private val pendingSince = HashMap<String, Long>()
    private val groupAtConnect = HashMap<String, String>()
    private val loopLinks = HashSet<String>()
    private var running = false
    private var searching = false
    private var myName = ""
    private val maxLinks = 5
    private val searchSeconds = 30
    private val startDelayMs = 10_000L                       // playback is this far after everyone confirmed
    private val maxFileBytes = 100L * 1024 * 1024
    private var wakeLock: PowerManager.WakeLock? = null

    // ---------- UI ----------
    private lateinit var nameEdit: EditText
    private lateinit var statusView: TextView
    private lateinit var linksView: TextView
    private lateinit var xferView: TextView
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private lateinit var searchBtn: Button
    private lateinit var sendBtn: Button
    private lateinit var forceBtn: Button
    private lateinit var stopBtn: Button
    private val logLines = ArrayList<String>()
    private val accent = Color.parseColor("#2563EB")

    // ---------- clocks ----------
    private val offsetMs = HashMap<String, Double>()         // neighbour clock minus my clock
    private val rttMs = HashMap<String, Double>()
    private class Burst(val k: Int) { var bestRtt = Double.MAX_VALUE; var bestOff = 0.0 }
    private val bursts = HashMap<String, Burst>()
    private var burstCounter = 0

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    // ---------- transfers ----------
    private class Xfer(
        val id: String, val name: String, val size: Long, val sha: String,
        val originId: String, val originName: String, val parent: String?
    ) {
        var file: File? = null
        var have = false
        var finished = false
        var state = ""
        var recvBytes = 0L
        var ackSent = false
        var startId: String? = null
        var playAt = 0L
        var player: MediaPlayer? = null
        var fire: Runnable? = null
        var confirmed = ArrayList<String>()
        val children = HashSet<String>()
        val acked = HashMap<String, String>()                // child endpoint -> "id:name,id:name"
        val sent = HashMap<String, Long>()                   // child endpoint -> bytes sent
    }
    private val xfers = HashMap<String, Xfer>()
    private var current: Xfer? = null
    private val sendingPayloads = HashMap<Long, Pair<String, String>>()   // payloadId -> (fileId, endpoint)
    private val incoming = HashMap<Long, Payload>()
    private val payloadMeta = HashMap<Long, String>()        // payloadId -> fileId
    private val donePayloads = HashSet<Long>()
    private val seenStops = HashSet<String>()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            for (ep in neighbors.keys.toList()) syncLink(ep)
            clearStalePending()
            handler.postDelayed(this, 3000)
        }
    }
    private val uiTick = object : Runnable {
        override fun run() {
            if (!running) return
            refreshUi()
            handler.postDelayed(this, 250)
        }
    }
    private val searchTimeout = Runnable { stopSearch("timed out after $searchSeconds s") }

    // =====================================================================================
    // UI
    // =====================================================================================

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tv(text: String, sp: Float, bold: Boolean = false, color: Int = Color.parseColor("#111827")) =
        TextView(this).apply {
            this.text = text; textSize = sp; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(4), 0, dp(4))
        }

    private fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = Nearby.getConnectionsClient(this)
        val prefs = getSharedPreferences("syncplay", Context.MODE_PRIVATE)
        var saved = prefs.getString("name", null)
        if (saved == null) {
            saved = (1..3).map { ('A'..'Z').random() }.joinToString("")
            prefs.edit().putString("name", saved).apply()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }
        root.addView(tv("SyncPlay", 26f, true, accent))
        root.addView(tv("Send an audio file to everyone in the group, then play it on all phones at the same time.", 14f))

        nameEdit = EditText(this).apply { setText(saved); hint = "Your name"; setSingleLine() }
        root.addView(tv("Your name", 12f))
        root.addView(nameEdit)

        startBtn = btn("Start session") { if (running) stopSession() else requestPermsThenStart() }
        searchBtn = btn("Search for devices") { startSearch() }
        sendBtn = btn("Pick audio and send to everyone") { pickAudio() }
        forceBtn = btn("Start without waiting for the rest") { forceStart() }
        stopBtn = btn("Stop / cancel playback") { stopCurrentEverywhere() }
        for (b in listOf(startBtn, searchBtn, sendBtn, forceBtn, stopBtn)) root.addView(b)

        statusView = tv("Not running", 14f, true)
        linksView = tv("", 13f)
        xferView = tv("No file yet.", 14f)
        logView = tv("", 10f, false, Color.parseColor("#4B5563")).apply { typeface = Typeface.MONOSPACE }
        root.addView(statusView)
        root.addView(tv("Linked phones", 12f, true))
        root.addView(linksView)
        root.addView(tv("Audio", 12f, true))
        root.addView(xferView)
        root.addView(btn("Share log") { shareLog() })
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (running) stopSession()
    }

    private fun refreshUi() {
        val x = current
        startBtn.text = if (running) "Stop session" else "Start session"
        nameEdit.isEnabled = !running
        searchBtn.isEnabled = running && !searching
        searchBtn.text = if (searching) "Searching..." else "Search for devices"
        sendBtn.isEnabled = running && neighbors.isNotEmpty() && (x == null || x.finished)
        forceBtn.visibility = if (x != null && x.parent == null && x.have && !x.ackSent && !x.finished) View.VISIBLE else View.GONE
        stopBtn.isEnabled = x != null && !x.finished

        if (running) {
            val n = neighbors.size
            statusView.text = "$n link${if (n == 1) "" else "s"}  ·  ${if (searching) "Searching" else "Idle"}  ·  group $groupId"
        } else statusView.text = "Not running"

        linksView.text = if (neighbors.isEmpty()) "None yet. Press Start session, then Search on both phones."
        else neighbors.keys.joinToString("\n") {
            val off = offsetMs[it]
            "• ${lab(it)}  " + if (off == null) "(clock not synced yet)" else "(clock offset %.1f ms, round trip %.0f ms)".format(off, rttMs[it] ?: 0.0)
        }

        xferView.text = if (x == null) "No file yet. Any phone in the group can pick an audio file." else describe(x)
        logView.text = logLines.takeLast(60).joinToString("\n")
    }

    private fun describe(x: Xfer): String {
        val sb = StringBuilder()
        sb.append("${x.name} (${x.size / 1024} KB)\nFrom: ${x.originName}\n")
        sb.append("Status: ${x.state}\n")
        if (x.parent == null) {
            for (ep in x.children) sb.append("  → ${lab(ep)}: ${pct(x.sent[ep] ?: 0L, x.size)}%${if (x.acked.containsKey(ep)) "  confirmed" else ""}\n")
            if (x.ackSent) sb.append("${x.confirmed.size} phone(s) confirmed (including this one)\n")
        } else if (!x.have) sb.append("Receiving: ${pct(x.recvBytes, x.size)}%\n")
        if (x.playAt > 0 && !x.finished) {
            val left = x.playAt - nowMs()
            sb.append(if (left > 0) "Plays in %.1f s".format(left / 1000.0) else "Playing")
        }
        return sb.toString()
    }

    private fun pct(a: Long, b: Long) = if (b <= 0) 0 else (a * 100 / b).toInt().coerceIn(0, 100)

    private fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date()) + "  " + msg
        logLines.add(line)
        if (logLines.size > 400) logLines.removeAt(0)
    }

    private fun shareLog() {
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, logLines.joinToString("\n")) }
        startActivity(Intent.createChooser(i, "Share log"))
    }

    private fun lab(ep: String): String = "${neighbors[ep] ?: pending[ep] ?: "?"}/${idOf[ep] ?: ep}"

    private fun describe(e: Exception): String =
        if (e is ApiException) "code ${e.statusCode} (${ConnectionsStatusCodes.getStatusCodeString(e.statusCode)})" else (e.message ?: e.toString())

    private fun clean(s: String) = s.replace(Regex("[|,:\\n]"), " ").trim().ifEmpty { "?" }

    // =====================================================================================
    // Permissions, session, search
    // =====================================================================================

    private fun neededPermissions(): Array<String> {
        val l = mutableListOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            l += Manifest.permission.BLUETOOTH_ADVERTISE
            l += Manifest.permission.BLUETOOTH_CONNECT
            l += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.NEARBY_WIFI_DEVICES
        return l.toTypedArray()
    }

    private fun requestPermsThenStart() {
        val missing = neededPermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startSession() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) startSession()
        else Toast.makeText(this, "Permissions are needed to find nearby phones", Toast.LENGTH_LONG).show()
    }

    private fun startSession() {
        myName = clean(nameEdit.text.toString())
        getSharedPreferences("syncplay", Context.MODE_PRIVATE).edit().putString("name", myName).apply()
        running = true
        groupId = myId
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "syncplay:session").apply { acquire() }
        log("SESSION start: \"$myName\"/$myId, group $groupId")
        handler.postDelayed(tick, 3000)
        handler.post(uiTick)
        startSearch()
    }

    private fun stopSession() {
        stopSearch("session stopped")
        for (x in xfers.values) stopLocal(x, "session stopped")
        running = false
        handler.removeCallbacks(tick)
        handler.removeCallbacks(uiTick)
        client.stopAllEndpoints()
        neighbors.clear(); idOf.clear(); pending.clear(); pendingSince.clear()
        groupAtConnect.clear(); loopLinks.clear(); offsetMs.clear(); rttMs.clear(); bursts.clear()
        sendingPayloads.clear(); incoming.clear(); payloadMeta.clear(); donePayloads.clear()
        xfers.values.forEach { it.file?.delete() }
        xfers.clear(); current = null
        groupId = myId
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        log("SESSION stopped")
        refreshUi()
    }

    private fun advName() = "$myId|$groupId|$myName"

    private fun startSearch() {
        if (!running || searching) return
        searching = true
        log("SEARCH start (group $groupId). Both phones must be searching at the same time.")
        val adv = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        client.startAdvertising(advName(), serviceId, connectionCallback, adv)
            .addOnFailureListener { log("advertising FAILED: ${describe(it)}") }
        val disc = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        client.startDiscovery(serviceId, discoveryCallback, disc)
            .addOnFailureListener { log("discovery FAILED: ${describe(it)}") }
        handler.postDelayed(searchTimeout, searchSeconds * 1000L)
        refreshUi()
    }

    private fun stopSearch(reason: String) {
        if (!searching) return
        searching = false
        handler.removeCallbacks(searchTimeout)
        client.stopAdvertising()
        client.stopDiscovery()
        log("SEARCH stop: $reason")
        refreshUi()
    }

    private fun clearStalePending() {
        val now = nowMs()
        for (id in pendingSince.filter { now - it.value > 15000 }.keys.toList()) {
            pendingSince.remove(id); pending.remove(id); groupAtConnect.remove(id)
            log("connection attempt with $id never finished: cleared")
        }
    }

    // =====================================================================================
    // Links and groups (keeps the network a tree)
    // =====================================================================================

    private class Adv(val id: String, val group: String, val name: String)

    private fun parseAdv(s: String): Adv? {
        val p = s.split("|", limit = 3)
        return if (p.size < 3) null else Adv(p[0], p[1], p[2])
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            val adv = parseAdv(info.endpointName) ?: return
            idOf[endpointId] = adv.id
            when {
                neighbors.containsKey(endpointId) || pending.containsKey(endpointId) -> {}
                adv.group == groupId -> log("found ${adv.name}: already in my group, skipped (would make a loop)")
                neighbors.size >= maxLinks -> log("found ${adv.name}: skipped, I already have $maxLinks links")
                myId < adv.id -> {
                    log("found ${adv.name}/${adv.id}: I start the connection")
                    pending[endpointId] = adv.name
                    pendingSince[endpointId] = nowMs()
                    client.requestConnection(advName(), endpointId, connectionCallback)
                        .addOnFailureListener {
                            pending.remove(endpointId); pendingSince.remove(endpointId)
                            log("request FAILED: ${describe(it)}")
                        }
                }
                else -> log("found ${adv.name}/${adv.id}: waiting for them to connect (they must be searching too)")
            }
        }
        override fun onEndpointLost(endpointId: String) {}
    }

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val adv = parseAdv(info.endpointName)
            if (adv == null || adv.group == groupId || neighbors.size >= maxLinks) {
                log("connection from ${info.endpointName} rejected")
                pending.remove(endpointId); pendingSince.remove(endpointId)
                client.rejectConnection(endpointId)
                return
            }
            idOf[endpointId] = adv.id
            pending[endpointId] = adv.name
            pendingSince[endpointId] = nowMs()
            groupAtConnect[endpointId] = groupId
            client.acceptConnection(endpointId, payloadCallback)
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val name = pending.remove(endpointId)
            pendingSince.remove(endpointId)
            if (result.status.isSuccess && name != null) {
                neighbors[endpointId] = name
                log("LINKED with ${lab(endpointId)} (${neighbors.size} link(s))")
                send(endpointId, "HELLO|${groupAtConnect[endpointId] ?: groupId}")
                syncLink(endpointId)
                stopSearch("linked with $name")
            } else {
                groupAtConnect.remove(endpointId)
                log("connection FAILED: code ${result.status.statusCode}")
            }
            refreshUi()
        }

        override fun onDisconnected(endpointId: String) {
            if (!running) return
            val lab = lab(endpointId)
            val name = neighbors.remove(endpointId)
            groupAtConnect.remove(endpointId); offsetMs.remove(endpointId); rttMs.remove(endpointId); bursts.remove(endpointId)
            if (name != null) {
                log("link with $lab dropped (${neighbors.size} link(s) left)")
                for (x in xfers.values.toList()) {
                    if (x.children.remove(endpointId)) { log("  ${x.name}: lost a branch, continuing without it"); checkAck(x) }
                    if (x.parent == endpointId && !x.have && !x.finished) { x.state = "aborted: lost the phone sending the file"; x.finished = true }
                }
                if (!loopLinks.remove(endpointId)) setGroup("$myId${Random.nextInt(256).toString(16)}", "link dropped", null)
            }
            refreshUi()
        }
    }

    private fun setGroup(g: String, why: String, except: String?) {
        if (g == groupId) return
        log("GROUP $groupId -> $g ($why)")
        groupId = g
        for (ep in neighbors.keys) if (ep != except) send(ep, "GROUP|$g")
    }

    private fun handleHello(from: String, theirGroup: String) {
        val mine = groupAtConnect[from] ?: groupId
        if (theirGroup == mine) {
            loopLinks.add(from)
            log("LOOP: ${lab(from)} was already in my group. Closing that link.")
            if (myId > (idOf[from] ?: "")) client.disconnectFromEndpoint(from)
        } else if (theirGroup < groupId) setGroup(theirGroup, "merged with ${lab(from)}", from)
    }

    // =====================================================================================
    // Packets
    // =====================================================================================

    private fun send(ep: String, s: String) { client.sendPayload(ep, Payload.fromBytes(s.toByteArray())) }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val arrival = SystemClock.elapsedRealtimeNanos()
            when (payload.type) {
                Payload.Type.BYTES -> { val b = payload.asBytes() ?: return; dispatch(endpointId, String(b), arrival) }
                Payload.Type.FILE -> incoming[payload.id] = payload
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, u: PayloadTransferUpdate) {
            val pid = u.payloadId
            val out = sendingPayloads[pid]
            if (out != null) {
                val x = xfers[out.first]
                x?.sent?.put(out.second, u.bytesTransferred)
                if (u.status == PayloadTransferUpdate.Status.SUCCESS) sendingPayloads.remove(pid)
                else if (u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED) {
                    sendingPayloads.remove(pid)
                    if (x != null) { log("sending ${x.name} to ${lab(out.second)} FAILED"); x.children.remove(out.second); checkAck(x) }
                }
                return
            }
            if (incoming.containsKey(pid)) {
                payloadMeta[pid]?.let { xfers[it]?.recvBytes = u.bytesTransferred }
                if (u.status == PayloadTransferUpdate.Status.SUCCESS) { donePayloads.add(pid); tryFinishReceive(pid) }
                else if (u.status == PayloadTransferUpdate.Status.FAILURE || u.status == PayloadTransferUpdate.Status.CANCELED) {
                    incoming.remove(pid)
                    val x = payloadMeta[pid]?.let { xfers[it] }
                    if (x != null) failReceive(x, "transfer failed")
                }
            }
        }
    }

    private fun dispatch(ep: String, s: String, arrivalNanos: Long) {
        val p = s.split("|")
        try {
            when (p[0]) {
                "HELLO" -> handleHello(ep, p[1])
                "GROUP" -> if (p[1] != groupId) setGroup(p[1], "told by ${lab(ep)}", ep)
                "PING" -> send(ep, "PONG|${p[1]}|${p[2]}|$arrivalNanos|${SystemClock.elapsedRealtimeNanos()}")
                "PONG" -> handlePong(ep, p)
                "META" -> handleMeta(ep, p)
                "ACK" -> { val x = xfers[p[1]] ?: return; x.acked[ep] = p.getOrElse(2) { "" }; checkAck(x) }
                "FAIL" -> { val x = xfers[p[1]] ?: return; log("${lab(ep)} could not use the file"); x.children.remove(ep); checkAck(x) }
                "START" -> handleStart(ep, p)
                "STOP" -> handleStop(ep, p)
            }
        } catch (e: Exception) {
            log("bad packet from ${lab(ep)}: ${e.message}")
        }
    }

    // =====================================================================================
    // Clock sync (NTP style, per link)
    // =====================================================================================

    private fun syncLink(ep: String) {
        val b = Burst(++burstCounter)
        bursts[ep] = b
        for (i in 0 until 6) handler.postDelayed({
            if (neighbors.containsKey(ep) && bursts[ep] === b) send(ep, "PING|${b.k}|${SystemClock.elapsedRealtimeNanos()}")
        }, i * 120L)
    }

    private fun handlePong(ep: String, p: List<String>) {
        val t3 = SystemClock.elapsedRealtimeNanos()
        val b = bursts[ep] ?: return
        if (p[1].toInt() != b.k) return
        val t0 = p[2].toLong(); val t1 = p[3].toLong(); val t2 = p[4].toLong()
        val rtt = ((t3 - t0) - (t2 - t1)) / 1e6
        val off = (((t1 - t0) + (t2 - t3)) / 2.0) / 1e6
        if (rtt < b.bestRtt) {
            b.bestRtt = rtt; b.bestOff = off
            val prev = rttMs[ep]
            if (prev == null || rtt <= prev * 2 + 20) { offsetMs[ep] = off; rttMs[ep] = rtt }   // ignore bursts made during heavy traffic
        }
    }

    private fun toNeighbourClock(ep: String, tLocal: Long): Long = tLocal + (offsetMs[ep] ?: 0.0).roundToLong()

    // =====================================================================================
    // Sending a file (origin) and relaying it
    // =====================================================================================

    private fun pickAudio() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*" }
        startActivityForResult(i, 7)
    }

    @Deprecated("fine for a simple Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == 7 && resultCode == RESULT_OK && uri != null) originate(uri)
    }

    private fun originate(uri: Uri) {
        state("Reading the file...")
        Thread {
            val id = UUID.randomUUID().toString().take(8)
            val dest = File(cacheDir, "f_$id")
            var name = "audio"
            var err: String? = null
            var sha = ""
            try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) { val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = c.getString(i) }
                }
                val md = MessageDigest.getInstance("SHA-256")
                contentResolver.openInputStream(uri)!!.use { i -> dest.outputStream().use { o ->
                    val buf = ByteArray(65536)
                    while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n); o.write(buf, 0, n) }
                } }
                sha = md.digest().joinToString("") { "%02x".format(it) }
                if (dest.length() > maxFileBytes) err = "File is too big (limit ${maxFileBytes / 1024 / 1024} MB)"
                else MediaPlayer().apply { setDataSource(dest.path); prepare(); release() }   // fails if it is not playable audio
            } catch (e: Exception) { err = "Cannot use this file: ${e.message}" }
            runOnUiThread {
                if (err != null) { dest.delete(); Toast.makeText(this, err, Toast.LENGTH_LONG).show(); log(err!!); refreshUi(); return@runOnUiThread }
                beginOrigin(Xfer(id, clean(name), dest.length(), sha, myId, myName, null).also { it.file = dest })
            }
        }.start()
    }

    private fun state(s: String) { current?.state = s }

    private fun beginOrigin(x: Xfer) {
        if (neighbors.isEmpty()) { Toast.makeText(this, "No linked phones", Toast.LENGTH_SHORT).show(); x.file?.delete(); return }
        cleanupOld()
        xfers[x.id] = x; current = x
        x.have = true
        x.state = "Sending to everyone, waiting for confirmations"
        log("ORIGIN ${x.name} ${x.size} bytes sha ${x.sha.take(8)}")
        preparePlayer(x)
        forwardFile(x)
        checkAck(x)
        refreshUi()
    }

    private fun forwardFile(x: Xfer) {
        val f = x.file ?: return
        for (ep in neighbors.keys.toList()) {
            if (ep == x.parent) continue
            try {
                val p = Payload.fromFile(f)
                x.children.add(ep)
                send(ep, "META|${x.id}|${p.id}|${x.name}|${x.size}|${x.sha}|${x.originId}|${x.originName}")
                sendingPayloads[p.id] = Pair(x.id, ep)
                client.sendPayload(ep, p)
            } catch (e: Exception) { x.children.remove(ep); log("cannot send to ${lab(ep)}: ${e.message}") }
        }
    }

    // =====================================================================================
    // Receiving a file
    // =====================================================================================

    private fun handleMeta(from: String, p: List<String>) {
        val id = p[1]
        if (xfers.containsKey(id)) return
        val x = Xfer(id, p[3], p[4].toLong(), p[5], p[6], p[7], from)
        cleanupOld()
        xfers[id] = x; current = x
        x.state = "Receiving from ${lab(from)}"
        payloadMeta[p[2].toLong()] = id
        log("META ${x.name} ${x.size} bytes from ${lab(from)}")
        tryFinishReceive(p[2].toLong())
    }

    private fun tryFinishReceive(pid: Long) {
        val fileId = payloadMeta[pid] ?: return
        if (!donePayloads.contains(pid)) return
        val payload = incoming.remove(pid) ?: return
        val x = xfers[fileId] ?: return
        x.state = "Checking the file"
        Thread {
            val dest = File(cacheDir, "f_${x.id}")
            var err: String? = null
            try {
                val pf = payload.asFile()!!
                val uri = if (Build.VERSION.SDK_INT >= 29) pf.asUri() else null
                val ins: InputStream = if (uri != null) contentResolver.openInputStream(uri)!! else FileInputStream(pf.asJavaFile()!!)
                val md = MessageDigest.getInstance("SHA-256")
                ins.use { i -> dest.outputStream().use { o ->
                    val buf = ByteArray(65536)
                    while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n); o.write(buf, 0, n) }
                } }
                if (md.digest().joinToString("") { "%02x".format(it) } != x.sha) err = "file is damaged (hash mismatch)"
                try { if (uri != null) contentResolver.delete(uri, null, null) else pf.asJavaFile()?.delete() } catch (_: Exception) {}
            } catch (e: Exception) { err = e.message ?: e.toString() }
            runOnUiThread {
                if (err != null) { dest.delete(); failReceive(x, err!!); return@runOnUiThread }
                x.file = dest; x.have = true
                x.state = "Have the file, waiting for the others"
                log("RECEIVED ${x.name}, hash OK")
                preparePlayer(x)
                forwardFile(x)
                checkAck(x)
                refreshUi()
            }
        }.start()
    }

    private fun failReceive(x: Xfer, why: String) {
        log("receive of ${x.name} FAILED: $why")
        x.state = "Failed: $why"; x.finished = true
        x.parent?.let { if (neighbors.containsKey(it)) send(it, "FAIL|${x.id}") }
    }

    // =====================================================================================
    // Confirmations (ACK goes up the tree)
    // =====================================================================================

    private fun checkAck(x: Xfer) {
        if (!x.have || x.ackSent || x.finished) return
        if (!x.children.all { x.acked.containsKey(it) }) return
        x.ackSent = true
        val members = ArrayList<String>()
        members.add("$myId:$myName")
        for (ep in x.children) x.acked[ep]?.takeIf { it.isNotEmpty() }?.let { members.add(it) }
        x.confirmed = ArrayList(members.joinToString(",").split(","))
        val par = x.parent
        if (par != null) {
            if (neighbors.containsKey(par)) send(par, "ACK|${x.id}|${members.joinToString(",")}")
            x.state = "Confirmed. Waiting for the start time"
        } else {
            x.state = "All ${x.confirmed.size} phone(s) have the file. Syncing clocks..."
            log("ALL CONFIRMED: ${x.confirmed.joinToString { it.substringAfter(':') }}")
            for (ep in neighbors.keys.toList()) syncLink(ep)
            handler.postDelayed({ if (!x.finished) doStart(x) }, 1500)
        }
        refreshUi()
    }

    private fun forceStart() {
        val x = current ?: return
        if (x.parent != null) return
        x.children.retainAll { x.acked.containsKey(it) }
        log("START WITHOUT WAITING for the rest")
        checkAck(x)
    }

    // =====================================================================================
    // Scheduled start
    // =====================================================================================

    private fun doStart(x: Xfer) {
        val sid = UUID.randomUUID().toString().take(6)
        val t = nowMs() + startDelayMs
        x.startId = sid
        log("START: playing in ${startDelayMs / 1000} s")
        floodStart(x, sid, t, null)
        schedulePlay(x, t)
    }

    private fun floodStart(x: Xfer, sid: String, tLocal: Long, except: String?) {
        for (ep in neighbors.keys.toList()) if (ep != except) send(ep, "START|${x.id}|$sid|${toNeighbourClock(ep, tLocal)}")
    }

    private fun handleStart(from: String, p: List<String>) {
        val x = xfers[p[1]] ?: run { log("START for a file I do not have"); return }
        if (x.startId == p[2]) return
        x.startId = p[2]
        val t = p[3].toLong()                       // already in MY clock
        floodStart(x, p[2], t, from)                // pass on first, with no delay
        if (x.have) schedulePlay(x, t) else { x.state = "Missed the start: file not received"; log("START but file not ready") }
    }

    private fun preparePlayer(x: Xfer) {
        val f = x.file ?: return
        Thread {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    setDataSource(f.path); prepare()
                }
                runOnUiThread { if (x.finished) mp.release() else x.player = mp }
            } catch (e: Exception) { runOnUiThread { log("cannot prepare player: ${e.message}") } }
        }.start()
    }

    private fun schedulePlay(x: Xfer, t: Long) {
        x.playAt = t
        x.state = "Scheduled"
        x.fire?.let { handler.removeCallbacks(it) }
        val r = Runnable { fire(x) }
        x.fire = r
        handler.postDelayed(r, maxOf(0L, t - nowMs() - 40))
        log("scheduled in ${t - nowMs()} ms")
    }

    private fun fire(x: Xfer) {
        if (x.finished) return
        val remaining = x.playAt - nowMs()
        if (remaining > 40) { handler.postDelayed({ fire(x) }, remaining - 40); return }   // timer woke early
        val mp = x.player ?: run {
            try { MediaPlayer().apply { setDataSource(x.file!!.path); prepare() }.also { x.player = it } }
            catch (e: Exception) { log("cannot play: ${e.message}"); return }
        }
        val targetNs = x.playAt * 1_000_000L
        while (SystemClock.elapsedRealtimeNanos() < targetNs) { /* spin the last few ms */ }
        val late = nowMs() - x.playAt
        if (late > 50 && late < mp.duration) mp.seekTo(late.toInt())      // joined late: skip into the song
        mp.setOnCompletionListener { x.state = "Finished"; x.finished = true; log("finished"); refreshUi() }
        mp.start()
        x.state = "Playing"
        log("PLAY started ${late} ms after the planned time")
    }

    // =====================================================================================
    // Stop
    // =====================================================================================

    private fun stopCurrentEverywhere() {
        val x = current ?: return
        val sid = UUID.randomUUID().toString().take(6)
        seenStops.add(sid)
        for (ep in neighbors.keys.toList()) send(ep, "STOP|${x.id}|$sid")
        stopLocal(x, "stopped here")
        refreshUi()
    }

    private fun handleStop(from: String, p: List<String>) {
        if (!seenStops.add(p[2])) return
        for (ep in neighbors.keys.toList()) if (ep != from) send(ep, "STOP|${p[1]}|${p[2]}")
        xfers[p[1]]?.let { stopLocal(it, "stopped by ${lab(from)}") }
        refreshUi()
    }

    private fun stopLocal(x: Xfer, why: String) {
        x.fire?.let { handler.removeCallbacks(it) }
        x.player?.let { try { if (it.isPlaying) it.stop() } catch (_: Exception) {}; it.release() }
        x.player = null
        if (!x.finished) log("STOP ${x.name}: $why")
        x.finished = true
        x.state = "Stopped"
    }

    private fun cleanupOld() {
        for (x in xfers.values.filter { it.finished }) { x.file?.delete(); x.player?.release(); x.player = null }
        xfers.entries.removeIf { it.value.finished }
    }
}
