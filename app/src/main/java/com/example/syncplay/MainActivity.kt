package com.example.syncplay

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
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
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.BitSet
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong
import kotlin.random.Random

private const val CHUNK = 28 * 1024      // bytes of audio per packet (Nearby allows up to 32 KB)
private const val WINDOW = 4             // packets in flight per link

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
    private lateinit var btOnlyBox: CheckBox
    private lateinit var lanBox: CheckBox
    private var lanOn = true
    private var lan: LanLink? = null
    private var lanAddr = ""
    private val lanConns = HashMap<String, LanLink.Conn>()
    private val lanDialing = HashMap<String, Long>()
    private var btOnly = true
    private lateinit var statusView: TextView
    private lateinit var linksView: TextView
    private lateinit var xferView: TextView
    private lateinit var logView: TextView
    private lateinit var startBtn: Button
    private lateinit var searchBtn: Button
    private lateinit var sendBtn: Button
    private lateinit var videoBtn: Button
    private lateinit var offsetEdit: EditText
    private lateinit var videoView: SurfaceView
    private var videoHolder: SurfaceHolder? = null
    private lateinit var forceBtn: Button
    private lateinit var stopBtn: Button
    private val logLines = ArrayList<String>()
    private val accent = Color.parseColor("#2563EB")

    // ---------- clocks ----------
    private val offsetMs = HashMap<String, Double>()         // neighbour clock minus my clock
    private val rttMs = HashMap<String, Double>()
    private class Burst(val k: Int, val force: Boolean) { var bestRtt = Double.MAX_VALUE; var bestOff = 0.0 }
    private val bursts = HashMap<String, Burst>()
    private var burstCounter = 0

    private fun nowMs(): Long = SystemClock.elapsedRealtime()

    // ---------- transfers ----------
    private class Out(val ep: String) { var next = 0; var inflight = 0; var sentBytes = 0L; var lastAct = 0L }

    private class Xfer(
        val id: String, val name: String, val size: Long, val sha: String,
        val originId: String, val originName: String, val parent: String?, val prefix: Long
    ) {
        val nChunks = ((size + CHUNK - 1) / CHUNK).toInt()
        var file: File? = null
        var writer: RandomAccessFile? = null
        var reader: RandomAccessFile? = null
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") val lock = Object()
        val got = BitSet()
        var contigIdx = 0            // chunks 0 until contigIdx have all arrived
        var contig = 0L              // bytes from the start that are ready to play
        var closed = false
        var cancelled = false
        var complete = false
        var note = ""
        var have = false             // the first part (prefix) has arrived
        var finished = false
        var state = ""
        var ackSent = false
        var startId: String? = null
        var startPending = false
        var videoUri: Uri? = null              // sender only: the video to show on this phone
        var sendLimit = Int.MAX_VALUE          // sender: only packets below this index may be sent (pause after the first part)
        var syncSid: String? = null
        var syncDone = false                   // my own clock measurements are finished
        var syncReported = false
        val syncKids = HashSet<String>()
        val syncedFrom = HashSet<String>()
        var playAt = 0L
        var player: MediaPlayer? = null
        var preparing = false
        var fire: Runnable? = null
        var confirmed = ArrayList<String>()
        val children = HashSet<String>()
        val acked = HashMap<String, String>()                // child endpoint -> "id:name,id:name"
        val outs = HashMap<String, Out>()
    }
    private val xfers = HashMap<String, Xfer>()
    private var current: Xfer? = null
    private val sendingPayloads = HashMap<Long, Pair<String, String>>()   // payloadId -> (fileId, endpoint)
    private val orphans = HashMap<String, ArrayList<ByteArray>>()         // chunks that arrived before their META
    private val seenStops = HashSet<String>()

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val busy = current?.let { x -> !x.finished && (!x.complete || x.outs.values.any { o -> o.next < x.nChunks }) } ?: false
            if (!busy) for (ep in neighbors.keys.toList()) syncLink(ep)
            clearStalePending()
            for (x in xfers.values.toList()) for (o in x.outs.values.toList())
                if (o.inflight > 0 && nowMs() - o.lastAct > 5000) { o.inflight = 0; pump(x, o) }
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
        btOnlyBox = CheckBox(this).apply {
            text = "Bluetooth-only search and connect (no Wi-Fi network needed)"
            isChecked = prefs.getBoolean("btOnly", true)
        }
        root.addView(btOnlyBox)
        lanBox = CheckBox(this).apply {
            text = "Also link to PCs on the same Wi-Fi network"
            isChecked = prefs.getBoolean("lanOn", true)
        }
        root.addView(lanBox)

        startBtn = btn("Start session") { if (running) stopSession() else requestPermsThenStart() }
        searchBtn = btn("Search for devices") { startSearch() }
        sendBtn = btn("Pick audio and send to everyone") { pickAudio() }
        videoBtn = btn("Play a video (its sound goes to everyone)") { pickVideo() }
        forceBtn = btn("Start without waiting for the rest") { forceStart() }
        stopBtn = btn("Stop / cancel playback") { stopCurrentEverywhere() }
        for (b in listOf(startBtn, searchBtn, sendBtn, videoBtn, forceBtn, stopBtn)) root.addView(b)
        videoView = SurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), dp(1))
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) { videoHolder = h }
                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
                override fun surfaceDestroyed(h: SurfaceHolder) { videoHolder = null }
            })
        }
        root.addView(videoView)
        offsetEdit = EditText(this).apply {
            hint = "0"; setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(prefs.getLong("offset", 0L).toString())
        }
        root.addView(tv("Start this phone earlier by (ms). Raise it if this phone is heard late.", 12f))
        root.addView(offsetEdit)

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
        btOnlyBox.isEnabled = !running
        lanBox.isEnabled = !running
        searchBtn.isEnabled = running && !searching
        searchBtn.text = if (searching) "Searching..." else "Search for devices"
        sendBtn.isEnabled = running && neighbors.isNotEmpty() && (x == null || x.finished)
        videoBtn.isEnabled = sendBtn.isEnabled
        forceBtn.visibility = if (x != null && x.parent == null && x.have && !x.ackSent && !x.finished) View.VISIBLE else View.GONE
        stopBtn.isEnabled = x != null && !x.finished

        if (running) {
            val n = neighbors.size
            statusView.text = "$n link${if (n == 1) "" else "s"}  ·  ${if (searching) "Searching" else "Idle"}  ·  group $groupId" + (if (lan != null) "\nPC link: $lanAddr" else "")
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
            for (o in x.outs.values) sb.append("  → ${lab(o.ep)}: sent ${pct(o.sentBytes, x.size)}%${if (x.acked.containsKey(o.ep)) "  start confirmed" else ""}\n")
            if (x.ackSent) sb.append("${x.confirmed.size} phone(s) confirmed (including this one)\n")
        } else sb.append("Received ${pct(x.contig, x.size)}%${if (x.have) "  (enough to play)" else ""}\n")
        if (x.note.isNotEmpty()) sb.append(x.note + "\n")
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

    private fun btOn(): Boolean = try {
        (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.isEnabled == true
    } catch (_: Exception) { false }

    private fun locOn(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 28) (getSystemService(Context.LOCATION_SERVICE) as LocationManager).isLocationEnabled else true
    } catch (_: Exception) { true }

    private fun wifiOn(): Boolean = try {
        (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).isWifiEnabled
    } catch (_: Exception) { false }

    private fun startSession(skipCheck: Boolean = false) {
        val bt = btOn(); val loc = locOn()
        if (!skipCheck && (!bt || !loc)) {
            val need = listOfNotNull(if (!bt) "Bluetooth" else null, if (!loc) "Location" else null).joinToString(" and ")
            AlertDialog.Builder(this)
                .setTitle("Turn on $need")
                .setMessage("Searching over Bluetooth only works when $need ${if (!bt && !loc) "are" else "is"} switched on. Android requires Location to be on for Bluetooth scanning, even though the app does not use your position.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(if (!bt) Settings.ACTION_BLUETOOTH_SETTINGS else Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton("Start anyway") { _, _ -> startSession(true) }
                .show()
            return
        }
        btOnly = btOnlyBox.isChecked
        lanOn = lanBox.isChecked
        myName = clean(nameEdit.text.toString()).take(12)
        getSharedPreferences("syncplay", Context.MODE_PRIVATE).edit().putString("name", myName).putBoolean("btOnly", btOnly).putBoolean("lanOn", lanOn).apply()
        log("Radios: bluetooth ${if (bt) "ON" else "OFF"}, location ${if (loc) "ON" else "OFF"}, wifi ${if (wifiOn()) "ON" else "OFF"}. Search mode: ${if (btOnly) "Bluetooth only" else "all radios (Bluetooth + Wi-Fi)"}")
        running = true
        groupId = myId
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "syncplay:session").apply { acquire() }
        log("SESSION start: \"$myName\"/$myId, group $groupId")
        handler.postDelayed(tick, 3000)
        handler.post(uiTick)
        if (lanOn) try {
            val l = LanLink(this, { arrayOf(myId, groupId, myName) }, lanListener)
            l.start(); lan = l
            lanAddr = "${l.localIp()}:${l.port}"
            log("PC link listening on $lanAddr")
        } catch (e: Exception) { log("PC link could not start: ${e.message}") }
        startSearch()
    }

    private fun stopSession() {
        stopSearch("session stopped")
        for (x in xfers.values) stopLocal(x, "session stopped")
        running = false
        handler.removeCallbacks(tick)
        handler.removeCallbacks(uiTick)
        client.stopAllEndpoints()
        lan?.stop(); lan = null
        lanConns.values.toList().forEach { it.close() }
        lanConns.clear(); lanDialing.clear()
        neighbors.clear(); idOf.clear(); pending.clear(); pendingSince.clear()
        groupAtConnect.clear(); loopLinks.clear(); offsetMs.clear(); rttMs.clear(); bursts.clear()
        sendingPayloads.clear(); orphans.clear()
        xfers.values.forEach { releaseX(it) }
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
        val adv = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).setLowPower(btOnly).build()
        client.startAdvertising(advName(), serviceId, connectionCallback, adv)
            .addOnFailureListener { log("advertising FAILED: ${describe(it)}") }
        val disc = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).setLowPower(btOnly).build()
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
                    if (x.syncKids.remove(endpointId)) checkSynced(x)
                    if (x.children.remove(endpointId)) { x.outs.remove(endpointId); log("  ${x.name}: lost a branch, continuing without it"); checkAck(x) }
                    if (x.parent == endpointId && !x.complete && !x.finished) {
                        if (!x.have) { x.state = "aborted: lost the phone sending the file"; x.finished = true }
                        else x.note = "Lost the link to the sender: only part of the audio arrived"
                    }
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
            if (myId > (idOf[from] ?: "")) disconnectEp(from)
        } else if (theirGroup < groupId) setGroup(theirGroup, "merged with ${lab(from)}", from)
    }

    // =====================================================================================
    // Packets
    // =====================================================================================

    private fun send(ep: String, s: String) {
        if (ep.startsWith("lan:")) lanConns[ep]?.send(s.toByteArray())
        else client.sendPayload(ep, Payload.fromBytes(s.toByteArray()))
    }

    private fun disconnectEp(ep: String) {
        if (ep.startsWith("lan:")) lanConns[ep]?.close() else client.disconnectFromEndpoint(ep)
    }

    // ---------- links to PCs over the local network ----------
    private val lanListener = object : LanLink.Listener {
        override fun onIdentity(c: LanLink.Conn, id: String, group: String, name: String, kind: String) { runOnUiThread { lanPeerUp(c, id, group, name, kind) } }
        override fun onFrame(c: LanLink.Conn, data: ByteArray, arrivalNanos: Long) { runOnUiThread { lanFrame(c, data, arrivalNanos) } }
        override fun onDown(c: LanLink.Conn) {
            runOnUiThread {
                val ep = c.ep ?: return@runOnUiThread
                if (lanConns[ep] === c) { lanConns.remove(ep); connectionCallback.onDisconnected(ep) }
            }
        }
        override fun onBeacon(id: String, group: String, name: String, host: String, port: Int, kind: String) { runOnUiThread { lanBeacon(id, group, name, host, port, kind) } }
    }

    private fun lanPeerUp(c: LanLink.Conn, id: String, group: String, name: String, kind: String) {
        if (!running || kind != "pc" || id == myId || group == groupId || neighbors.size >= maxLinks || idOf.containsValue(id)) {
            log("PC link from $name rejected (not a PC, same group, duplicate or full)")
            c.close(); return
        }
        val ep = "lan:$id"
        c.ep = ep
        lanConns[ep] = c
        idOf[ep] = id
        groupAtConnect[ep] = groupId
        neighbors[ep] = clean(name)
        log("LINKED (network) with PC ${lab(ep)} (${neighbors.size} link(s))")
        send(ep, "HELLO|$groupId")
        syncLink(ep)
        refreshUi()
    }

    private fun lanFrame(c: LanLink.Conn, data: ByteArray, arrivalNanos: Long) {
        val ep = c.ep ?: return
        if (!neighbors.containsKey(ep)) return
        if (data.isNotEmpty() && data[0] == 0.toByte()) handleChunk(ep, data) else dispatch(ep, String(data), arrivalNanos)
    }

    private fun lanBeacon(id: String, group: String, name: String, host: String, port: Int, kind: String) {
        if (!running || lan == null || kind != "pc" || id == myId || group == groupId) return
        if (neighbors.size >= maxLinks || idOf.containsValue(id) || !(myId < id)) return      // the lower id connects
        if (nowMs() - (lanDialing[id] ?: -100000L) < 10000) return
        lanDialing[id] = nowMs()
        log("found PC $name/$id on the network: connecting")
        Thread {
            try { lan?.connect(host, port) } catch (e: Exception) { runOnUiThread { log("cannot reach PC $name: ${e.message}") } }
        }.start()
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            val arrival = SystemClock.elapsedRealtimeNanos()
            if (payload.type != Payload.Type.BYTES) return
            val b = payload.asBytes() ?: return
            if (b.isNotEmpty() && b[0] == 0.toByte()) handleChunk(endpointId, b) else dispatch(endpointId, String(b), arrival)
        }

        override fun onPayloadTransferUpdate(endpointId: String, u: PayloadTransferUpdate) {
            if (u.status == PayloadTransferUpdate.Status.IN_PROGRESS) return
            val info = sendingPayloads.remove(u.payloadId) ?: return
            val x = xfers[info.first] ?: return
            val out = x.outs[info.second] ?: return
            out.lastAct = nowMs()
            if (u.status == PayloadTransferUpdate.Status.SUCCESS) { out.inflight = maxOf(0, out.inflight - 1); pump(x, out) }
            else { log("sending to ${lab(info.second)} FAILED, dropping that branch"); x.children.remove(info.second); x.outs.remove(info.second); checkAck(x) }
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
                "SYNC" -> handleSync(ep, p)
                "SYNCED" -> { val x = xfers[p[1]] ?: return; if (x.syncSid == p[2]) { x.syncedFrom.add(ep); checkSynced(x) } }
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

    /** force = a careful measurement on a quiet link (10 pings, always trusted). Otherwise a light check (6 pings). */
    private fun syncLink(ep: String, force: Boolean = false) {
        val b = Burst(++burstCounter, force)
        bursts[ep] = b
        val count = if (force) 10 else 6
        val gap = if (force) 100L else 120L
        for (i in 0 until count) handler.postDelayed({
            if (neighbors.containsKey(ep) && bursts[ep] === b) send(ep, "PING|${b.k}|${SystemClock.elapsedRealtimeNanos()}")
        }, i * gap)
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
            if (b.force || prev == null || rtt <= prev * 2 + 20) { offsetMs[ep] = off; rttMs[ep] = rtt }   // ignore bursts made during heavy traffic
        }
    }

    private fun toNeighbourClock(ep: String, tLocal: Long): Long = tLocal + (offsetMs[ep] ?: 0.0).roundToLong()

    // =====================================================================================
    // Streaming the file (sender and relays)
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
        if (requestCode == 8 && resultCode == RESULT_OK && uri != null) originateVideo(uri)
    }

    private fun pickVideo() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "video/*" }
        startActivityForResult(i, 8)
    }

    private fun adtsHeader(frameLen: Int, aot: Int, freq: Int, ch: Int): ByteArray {
        val h = ByteArray(7)
        h[0] = 0xFF.toByte(); h[1] = 0xF1.toByte()
        h[2] = ((((aot - 1) and 3) shl 6) or (freq shl 2) or (ch shr 2)).toByte()
        h[3] = (((ch and 3) shl 6) or (frameLen shr 11)).toByte()
        h[4] = ((frameLen shr 3) and 0xFF).toByte()
        h[5] = (((frameLen and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }

    /**
     * Video: the sound is copied out of the video WITHOUT re-encoding (MP3 as is, AAC wrapped in ADTS so it can
     * be streamed). The video itself is only played on this phone. Other sound formats need the PC app.
     */
    private fun originateVideo(uri: Uri) {
        Toast.makeText(this, "Taking the sound out of the video...", Toast.LENGTH_SHORT).show()
        Thread {
            val id = UUID.randomUUID().toString().take(8)
            val dest = File(cacheDir, "f_$id")
            var name = "video"
            var err: String? = null
            var sha = ""
            var dur = 0L
            var ext = "mp3"
            try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) { val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = c.getString(i) }
                }
                val ex = MediaExtractor()
                ex.setDataSource(this, uri, null)
                var track = -1
                var fmt: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) { track = i; fmt = f; break }
                }
                val mime = fmt?.getString(MediaFormat.KEY_MIME) ?: ""
                var aot = 2; var freq = 0; var ch = 2
                when {
                    track < 0 -> err = "This video has no sound track"
                    mime == "audio/mpeg" -> ext = "mp3"
                    mime == "audio/mp4a-latm" -> {
                        ext = "aac"
                        val bb = fmt!!.getByteBuffer("csd-0")
                        if (bb == null || bb.remaining() < 2) err = "Cannot read the sound settings of this video"
                        else {
                            val csd = ByteArray(bb.remaining()).also { bb.duplicate().get(it) }
                            aot = (csd[0].toInt() shr 3) and 0x1F
                            freq = ((csd[0].toInt() and 7) shl 1) or ((csd[1].toInt() shr 7) and 1)
                            ch = (csd[1].toInt() shr 3) and 0xF
                            if (aot !in 1..4 || freq > 12) err = "This video uses a sound type (HE-AAC) that a phone cannot send. Use the PC app for it."
                        }
                    }
                    else -> err = "This video's sound format ($mime) cannot be taken out on a phone. Send the video from the PC app instead."
                }
                if (err == null) {
                    ex.selectTrack(track)
                    val buf = java.nio.ByteBuffer.allocate(1 shl 20)
                    dest.outputStream().buffered().use { out ->
                        while (true) {
                            buf.clear()
                            val n = ex.readSampleData(buf, 0)
                            if (n < 0) break
                            if (ext == "aac") out.write(adtsHeader(n + 7, aot, freq, ch))
                            out.write(buf.array(), 0, n)
                            ex.advance()
                        }
                    }
                }
                ex.release()
                if (err == null) {
                    val md = MessageDigest.getInstance("SHA-256")
                    dest.inputStream().use { i -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) break; md.update(b, 0, n) } }
                    sha = md.digest().joinToString("") { "%02x".format(it) }
                    if (dest.length() > maxFileBytes) err = "The sound is too big (limit ${maxFileBytes / 1024 / 1024} MB)"
                    else MediaPlayer().apply { setDataSource(dest.path); prepare(); dur = duration.toLong(); release() }
                }
            } catch (e: Exception) { err = "Cannot use this video: ${e.message}" }
            runOnUiThread {
                if (err != null) { dest.delete(); Toast.makeText(this, err, Toast.LENGTH_LONG).show(); log(err!!); refreshUi(); return@runOnUiThread }
                val base = clean(name.substringBeforeLast('.')) + "." + ext
                beginOrigin(Xfer(id, base, dest.length(), sha, myId, myName, null, prefixFor(dest.length(), dur)).also { it.file = dest; it.videoUri = uri })
            }
        }.start()
    }

    // 10% of the file or 1 MB, whichever is smaller (but at least one packet)
    private fun prefixFor(size: Long, durMs: Long): Long {
        val rule = minOf((size + 9) / 10, 1_048_576L)
        val floor = if (durMs > 0) minOf(size * 20_000L / durMs, 4L * 1024 * 1024) else 0L   // about 20 s of audio
        return minOf(size, maxOf(minOf(CHUNK.toLong(), size), rule, floor))
    }

    private fun originate(uri: Uri) {
        Toast.makeText(this, "Reading the file...", Toast.LENGTH_SHORT).show()
        Thread {
            val id = UUID.randomUUID().toString().take(8)
            val dest = File(cacheDir, "f_$id")
            var name = "audio"
            var err: String? = null
            var sha = ""
            var dur = 0L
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
                else MediaPlayer().apply { setDataSource(dest.path); prepare(); dur = duration.toLong(); release() }   // fails if it is not playable audio
            } catch (e: Exception) { err = "Cannot use this file: ${e.message}" }
            runOnUiThread {
                if (err != null) { dest.delete(); Toast.makeText(this, err, Toast.LENGTH_LONG).show(); log(err!!); refreshUi(); return@runOnUiThread }
                beginOrigin(Xfer(id, clean(name), dest.length(), sha, myId, myName, null, prefixFor(dest.length(), dur)).also { it.file = dest })
            }
        }.start()
    }

    private fun beginOrigin(x: Xfer) {
        if (neighbors.isEmpty()) { Toast.makeText(this, "No linked phones", Toast.LENGTH_SHORT).show(); x.file?.delete(); return }
        cleanupOld()
        x.reader = RandomAccessFile(x.file, "r")
        x.have = true; x.complete = true
        x.contigIdx = x.nChunks; x.contig = x.size; x.got.set(0, x.nChunks)
        x.sendLimit = ((x.prefix + CHUNK - 1) / CHUNK).toInt()      // send only the first part for now
        x.state = "Sending the first part to everyone (then streaming pauses until playback starts)"
        xfers[x.id] = x; current = x
        log("ORIGIN ${x.name} ${x.size} bytes, first part ${x.prefix} bytes, ${x.nChunks} packets, sha ${x.sha.take(8)}")
        preparePlayer(x)
        startChildren(x)
        checkAck(x)
        refreshUi()
    }

    /** Tell every neighbour except the parent about the file and start streaming to them. Used by the sender AND by relays. */
    private fun startChildren(x: Xfer) {
        for (ep in neighbors.keys.toList()) {
            if (ep == x.parent) continue
            x.children.add(ep)
            val o = Out(ep)
            x.outs[ep] = o
            send(ep, "META|${x.id}|${x.name}|${x.size}|${x.sha}|${x.originId}|${x.originName}|${x.prefix}")
            log("-> ${lab(ep)}: streaming ${x.name}")
            pump(x, o)
        }
    }

    private fun chunkLen(x: Xfer, idx: Int): Int = minOf(CHUNK.toLong(), x.size - idx.toLong() * CHUNK).toInt()

    private fun readChunk(x: Xfer, idx: Int): ByteArray? {
        val r = x.reader ?: return null
        return try {
            val len = chunkLen(x, idx)
            val buf = ByteArray(13 + len)
            buf[0] = 0
            System.arraycopy(x.id.toByteArray(Charsets.US_ASCII), 0, buf, 1, 8)
            ByteBuffer.wrap(buf, 9, 4).putInt(idx)
            r.seek(idx.toLong() * CHUNK)
            r.readFully(buf, 13, len)
            buf
        } catch (e: Exception) { log("read error: ${e.message}"); null }
    }

    /** Send the next packets to one neighbour, in order, as far as I already have them. */
    private fun pump(x: Xfer, out: Out) {
        if (x.cancelled) return
        while (out.inflight < WINDOW && out.next < minOf(x.nChunks, x.sendLimit) && synchronized(x.lock) { x.got.get(out.next) }) {
            val data = readChunk(x, out.next) ?: return
            if (out.ep.startsWith("lan:")) {
                val conn = lanConns[out.ep] ?: return
                out.inflight++; out.next++; out.sentBytes += data.size - 13; out.lastAct = nowMs()
                conn.send(data) { runOnUiThread { out.inflight = maxOf(0, out.inflight - 1); out.lastAct = nowMs(); pump(x, out) } }
            } else {
                val p = Payload.fromBytes(data)
                sendingPayloads[p.id] = Pair(x.id, out.ep)
                out.inflight++; out.next++; out.sentBytes += data.size - 13; out.lastAct = nowMs()
                client.sendPayload(out.ep, p)
            }
        }
    }

    private fun pumpAll(x: Xfer) { for (o in x.outs.values.toList()) pump(x, o) }

    // =====================================================================================
    // Receiving (and relaying at the same time)
    // =====================================================================================

    private fun handleMeta(from: String, p: List<String>) {
        if (xfers.containsKey(p[1])) return
        val x = Xfer(p[1], p[2], p[3].toLong(), p[4], p[5], p[6], from, p[7].toLong())
        cleanupOld()
        val f = File(cacheDir, "f_${x.id}")
        try {
            RandomAccessFile(f, "rw").use { it.setLength(x.size) }
            x.file = f
            x.writer = RandomAccessFile(f, "rw")
            x.reader = RandomAccessFile(f, "r")
        } catch (e: Exception) { log("cannot create the file: ${e.message}"); return }
        xfers[x.id] = x; current = x
        x.state = "Receiving from ${lab(from)}"
        log("META ${x.name} ${x.size} bytes from ${lab(from)}; relaying to my other links")
        startChildren(x)                                   // relay right away, no waiting for the full file
        orphans.remove(x.id)?.forEach { storeChunk(x, ByteBuffer.wrap(it, 9, 4).int, it) }
        refreshUi()
    }

    private fun handleChunk(from: String, b: ByteArray) {
        if (b.size < 14) return
        val id = String(b, 1, 8, Charsets.US_ASCII)
        val x = xfers[id]
        if (x == null) { val l = orphans.getOrPut(id) { ArrayList() }; if (l.size < 300) l.add(b); return }
        storeChunk(x, ByteBuffer.wrap(b, 9, 4).int, b)
    }

    private fun storeChunk(x: Xfer, idx: Int, b: ByteArray) {
        val w = x.writer ?: return
        if (idx < 0 || idx >= x.nChunks) return
        if (synchronized(x.lock) { x.got.get(idx) }) return
        val len = b.size - 13
        if (len != chunkLen(x, idx)) { log("packet $idx has a wrong size, ignored"); return }
        try { w.seek(idx.toLong() * CHUNK); w.write(b, 13, len) } catch (e: Exception) { log("write error: ${e.message}"); return }
        synchronized(x.lock) {
            x.got.set(idx)
            while (x.contigIdx < x.nChunks && x.got.get(x.contigIdx)) x.contigIdx++
            x.contig = minOf(x.size, x.contigIdx.toLong() * CHUNK)
            x.lock.notifyAll()                             // wakes the player if it was waiting for data
        }
        if (!x.have && x.contig >= x.prefix) {
            x.have = true
            x.state = "Have the first part. Waiting for the start time"
            log("FIRST PART received (${x.contig} bytes)")
            preparePlayer(x)
            checkAck(x)
            if (x.startPending) schedulePlay(x, x.playAt)
        }
        pumpAll(x)
        if (x.contigIdx == x.nChunks && !x.complete) onComplete(x)
    }

    private fun onComplete(x: Xfer) {
        x.complete = true
        try { x.writer?.close() } catch (_: Exception) {}
        x.writer = null
        log("FULL FILE received, checking it")
        val f = x.file ?: return
        Thread {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i -> val buf = ByteArray(65536); while (true) { val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            val ok = md.digest().joinToString("") { "%02x".format(it) } == x.sha
            runOnUiThread { x.note = if (ok) "Full file verified" else "WARNING: file damaged (hash mismatch)"; log(x.note); refreshUi() }
        }.start()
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
            x.state = "Confirmed. Waiting for the start time (rest of the audio keeps arriving)"
        } else {
            log("FIRST PART CONFIRMED BY ALL: ${x.confirmed.joinToString { it.substringAfter(':') }}")
            beginSync(x, null)
            handler.postDelayed({ if (!x.finished && x.startId == null) { log("SYNC timed out, starting anyway"); doStart(x) } }, 10_000)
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
    /**
     * Quiet clock sync. Nobody is sending audio now, so ping times are clean. The sender floods SYNC;
     * every phone measures its clock offset to all its neighbours, then reports SYNCED up the tree.
     */
    private fun beginSync(x: Xfer, from: String?) {
        val sid = x.syncSid ?: UUID.randomUUID().toString().take(6)
        x.syncSid = sid
        x.syncKids.clear(); x.syncedFrom.clear()
        x.syncDone = false; x.syncReported = false
        for (ep in neighbors.keys.toList()) {
            if (ep == from) continue
            x.syncKids.add(ep)
            send(ep, "SYNC|${x.id}|$sid")
        }
        for (ep in neighbors.keys.toList()) syncLink(ep, true)
        if (from == null) x.state = "All ${x.confirmed.size} phone(s) have the first part. Syncing clocks on quiet links..."
        handler.postDelayed({ x.syncDone = true; checkSynced(x) }, 1500)
    }

    private fun handleSync(from: String, p: List<String>) {
        val x = xfers[p[1]] ?: return
        if (x.syncSid == p[2]) return
        x.syncSid = p[2]
        beginSync(x, from)
    }

    private fun checkSynced(x: Xfer) {
        if (!x.syncDone || x.syncReported || x.syncSid == null) return
        if (!x.syncedFrom.containsAll(x.syncKids)) return
        x.syncReported = true
        val par = x.parent
        if (par != null) { if (neighbors.containsKey(par)) send(par, "SYNCED|${x.id}|${x.syncSid}") }
        else if (!x.finished && x.startId == null) doStart(x)
    }

    private fun doStart(x: Xfer) {
        val sid = UUID.randomUUID().toString().take(6)
        val t = nowMs() + startDelayMs
        x.startId = sid
        log("START: playing in ${startDelayMs / 1000} s")
        floodStart(x, sid, t, null)
        schedulePlay(x, t)
        // streaming stays paused until 5 s after playback has started, then the rest of the audio flows
        handler.postDelayed({
            if (!x.finished) { x.sendLimit = Int.MAX_VALUE; log("RESUME streaming the rest of the audio"); pumpAll(x) }
        }, (t - nowMs()) + 5000)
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
        if (x.have) schedulePlay(x, t) else { x.playAt = t; x.startPending = true; log("START arrived before my first part; will join late") }
    }

    /** Reads the growing file. Waits when playback catches up with the data that has arrived. */
    private class StreamSource(val x: Xfer) : MediaDataSource() {
        private val raf = RandomAccessFile(x.file, "r")
        override fun getSize(): Long = if (x.name.endsWith(".aac")) -1 else x.size    // ADTS: a known size makes Android read the whole file first
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= x.size) return -1
            val deadline = SystemClock.elapsedRealtime() + 30_000
            return synchronized(x.lock) {
                while (x.contig <= position && !x.closed) {
                    val left = deadline - SystemClock.elapsedRealtime()
                    if (left <= 0) return -1
                    x.lock.wait(left)
                }
                if (x.closed) return -1
                val n = minOf(size.toLong(), x.contig - position).toInt()
                raf.seek(position)
                raf.read(buffer, offset, n)
            }
        }
        override fun close() { try { raf.close() } catch (_: Exception) {} }
    }

    private fun preparePlayer(x: Xfer) {
        if (x.player != null || x.preparing) return
        x.preparing = true
        if (x.videoUri != null) { prepareVideo(x); return }
        Thread {
            try {
                val src = StreamSource(x)
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    setOnErrorListener { _, what, extra -> runOnUiThread { log("player error $what/$extra") }; true }
                    setDataSource(src)
                    prepare()
                }
                runOnUiThread { x.preparing = false; if (x.finished || x.closed) mp.release() else { x.player = mp; log("player ready") } }
            } catch (e: Exception) { runOnUiThread { x.preparing = false; log("cannot prepare player: ${e.message}") } }
        }.start()
    }

    /** The sending phone plays the real video (with its own sound) from the original file. */
    private fun prepareVideo(x: Xfer) {
        Thread {
            try {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    setOnErrorListener { _, what, extra -> runOnUiThread { log("video error $what/$extra") }; true }
                    setDataSource(this@MainActivity, x.videoUri!!)
                    prepare()
                }
                runOnUiThread {
                    x.preparing = false
                    if (x.finished || x.closed) { mp.release(); return@runOnUiThread }
                    x.player = mp
                    showVideo(mp)
                    log("video player ready")
                }
            } catch (e: Exception) { runOnUiThread { x.preparing = false; log("cannot prepare video: ${e.message}") } }
        }.start()
    }

    private fun showVideo(mp: MediaPlayer) {
        val w = mp.videoWidth; val h = mp.videoHeight
        if (w <= 0 || h <= 0) return
        videoView.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            ((resources.displayMetrics.widthPixels - dp(32)).toLong() * h / w).toInt())
        videoHolder?.let { try { mp.setDisplay(it) } catch (_: Exception) {} }
    }

    private fun hideVideo() { videoView.layoutParams = LinearLayout.LayoutParams(dp(1), dp(1)) }

    private fun schedulePlay(x: Xfer, tIn: Long) {
        val off = offsetEdit.text.toString().trim().toLongOrNull() ?: 0L
        getSharedPreferences("syncplay", Context.MODE_PRIVATE).edit().putLong("offset", off).apply()
        val t = tIn - off                                  // this phone's own tuning; what is passed on to others is unchanged
        x.playAt = t
        x.startPending = false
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
        val mp = x.player
        if (mp == null) { preparePlayer(x); handler.postDelayed({ fire(x) }, 100); return }  // not ready yet: join as soon as it is
        val targetNs = x.playAt * 1_000_000L
        while (SystemClock.elapsedRealtimeNanos() < targetNs) { /* spin the last few ms */ }
        val late = nowMs() - x.playAt
        if (late > 50 && mp.duration > 0 && late < mp.duration) mp.seekTo(late.toInt())      // joined late: skip into the song
        mp.setOnCompletionListener { x.state = "Finished"; x.finished = true; log("finished"); if (x.videoUri != null) hideVideo(); refreshUi() }
        mp.start()
        x.state = "Playing"
        log("PLAY started $late ms after the planned time")
        handler.postDelayed({
            try { if (!x.finished) log("CHECK 2 s in: player position ${mp.currentPosition} ms, expected about ${nowMs() - x.playAt} ms") } catch (_: Exception) {}
        }, 2000)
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
        if (x.videoUri != null) hideVideo()
        x.fire?.let { handler.removeCallbacks(it) }
        x.cancelled = true
        x.closed = true
        synchronized(x.lock) { x.lock.notifyAll() }          // frees a player that is waiting for data
        x.player?.let { try { if (it.isPlaying) it.stop() } catch (_: Exception) {}; it.release() }
        x.player = null
        if (!x.finished) log("STOP ${x.name}: $why")
        x.finished = true
        x.state = "Stopped"
    }

    private fun releaseX(x: Xfer) {
        x.fire?.let { handler.removeCallbacks(it) }
        x.cancelled = true; x.closed = true
        synchronized(x.lock) { x.lock.notifyAll() }
        x.player?.let { try { it.release() } catch (_: Exception) {} }
        x.player = null
        try { x.writer?.close() } catch (_: Exception) {}
        try { x.reader?.close() } catch (_: Exception) {}
        x.writer = null; x.reader = null
        x.file?.delete()
    }

    private fun cleanupOld() {
        for (x in xfers.values.filter { it.finished }) releaseX(x)
        xfers.entries.removeIf { it.value.finished }
    }
}
