package com.example.syncplay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private var discovery: BeaconListener? = null
    private var dragging = false
    private var shownHosts = ""

    private val accent = Color.parseColor("#2563EB")
    private val ink = Color.parseColor("#111827")
    private val grey = Color.parseColor("#4B5563")

    private lateinit var nameEdit: EditText
    private lateinit var idlePanel: LinearLayout
    private lateinit var hostsBox: LinearLayout
    private lateinit var hostsHint: TextView
    private lateinit var ipEdit: EditText
    private lateinit var hostPanel: LinearLayout
    private lateinit var hostStatus: TextView
    private lateinit var playLocalBox: CheckBox
    private lateinit var playBtn: Button
    private lateinit var devicesView: TextView
    private lateinit var clientPanel: LinearLayout
    private lateinit var clientStatus: TextView
    private lateinit var sessionPanel: LinearLayout
    private lateinit var nowPlaying: TextView
    private lateinit var seek: SeekBar
    private lateinit var posView: TextView
    private lateinit var trimView: TextView
    private lateinit var logView: TextView

    private val refresher = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 250) }
    }

    // ---------------------------------------------------------------------------------- views

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun tv(text: String, sp: Float, bold: Boolean = false, color: Int = ink) = TextView(this).apply {
        this.text = text; textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun btn(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for (v in views) addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        prefs = getSharedPreferences("syncplay", Context.MODE_PRIVATE)
        Engine.trimMs = prefs.getInt("trim", 0)

        val root = column().apply { setPadding(dp(16), dp(24), dp(16), dp(16)) }
        root.addView(tv("SyncPlay", 26f, true, accent))
        root.addView(tv("One phone plays, every phone sounds at the same moment. All phones must be on the same Wi-Fi, or joined to the host phone's hotspot.", 14f))

        nameEdit = EditText(this).apply { setText(prefs.getString("name", Build.MODEL)); hint = "This phone's name"; setSingleLine() }
        root.addView(tv("This phone's name", 12f, color = grey))
        root.addView(nameEdit)

        // ---- idle: choose a role
        idlePanel = column()
        idlePanel.addView(btn("Host: play music from this phone") { startHost() })
        idlePanel.addView(tv("Or join a host:", 15f, true))
        hostsHint = tv("Looking for hosts on this network...", 13f, color = grey)
        idlePanel.addView(hostsHint)
        hostsBox = column()
        idlePanel.addView(hostsBox)
        ipEdit = EditText(this).apply {
            hint = "Host address, e.g. 192.168.1.20"; setSingleLine()
            setText(prefs.getString("lastIp", ""))
        }
        idlePanel.addView(row(ipEdit, btn("Join by address") { joinTyped() }))
        root.addView(idlePanel)

        // ---- host controls
        hostPanel = column()
        hostStatus = tv("", 14f, true)
        hostPanel.addView(hostStatus)
        hostPanel.addView(row(btn("Pick audio / video file") { pickFile() }, btn("Test beeps") { loadBeeps() }))
        playBtn = btn("Play") { Engine.host?.let { if (it.playing) it.pause() else it.play() } }
        hostPanel.addView(row(playBtn, btn("Stop") { Engine.host?.stop() }))
        playLocalBox = CheckBox(this).apply {
            text = "Also play on this phone"
            isChecked = true
            setOnCheckedChangeListener { _, on -> Engine.host?.setPlayLocal(on) }
        }
        hostPanel.addView(playLocalBox)
        hostPanel.addView(tv("Joined phones", 12f, true))
        devicesView = tv("", 13f)
        hostPanel.addView(devicesView)
        root.addView(hostPanel)

        // ---- client view
        clientPanel = column()
        clientStatus = tv("", 13f)
        clientPanel.addView(clientStatus)
        root.addView(clientPanel)

        // ---- shared session view: now playing, position, delay correction, leave
        sessionPanel = column()
        nowPlaying = tv("", 15f, true)
        sessionPanel.addView(nowPlaying)
        seek = SeekBar(this).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) posView.text = clock(p * 1000L) + " / " + clock(durationMs()) }
                override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(s: SeekBar) { dragging = false; Engine.host?.seek(s.progress * 1000L) }
            })
        }
        sessionPanel.addView(seek)
        posView = tv("", 13f, color = grey)
        sessionPanel.addView(posView)
        sessionPanel.addView(tv("Speaker delay correction for this phone", 12f, true))
        trimView = tv("", 13f)
        sessionPanel.addView(trimView)
        sessionPanel.addView(row(
            btn("-10") { trim(-10) }, btn("-1") { trim(-1) }, btn("0") { trim(-Engine.trimMs) }, btn("+1") { trim(1) }, btn("+10") { trim(10) }
        ))
        sessionPanel.addView(tv("Play \"Test beeps\" and stand between two phones. A double click means they differ: press + on the phone that is heard late (or - on the one heard early) until you hear one click. Bluetooth speakers or headphones usually need +100 to +250.", 12f, color = grey))
        sessionPanel.addView(btn("Leave session") { Engine.stop(this); refresh() })
        root.addView(sessionPanel)

        root.addView(tv("Log", 12f, true))
        root.addView(btn("Share log") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, Engine.logText()) }, "Share log"))
        })
        logView = tv("", 10f, color = grey).apply { typeface = Typeface.MONOSPACE }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(refresher)
        discovery?.stop(); discovery = null
    }

    // ---------------------------------------------------------------------------------- actions

    private fun myName(): String {
        val n = nameEdit.text.toString().replace(Regex("[\\t\\n]"), " ").trim().take(24).ifEmpty { Build.MODEL }
        prefs.edit().putString("name", n).apply()
        return n
    }

    private fun startHost() {
        val name = myName()
        discovery?.stop(); discovery = null
        Thread {
            val err = try { Engine.startHost(this, name); null } catch (e: Exception) { e.message ?: e.toString() }
            runOnUiThread {
                if (err != null) {
                    Engine.stop(this)
                    Toast.makeText(this, "Could not start hosting: $err", Toast.LENGTH_LONG).show()
                    Engine.log("host start failed: $err")
                } else playLocalBox.isChecked = true
                refresh()
            }
        }.start()
    }

    private fun join(ip: String) {
        val name = myName()
        prefs.edit().putString("lastIp", ip).apply()
        discovery?.stop(); discovery = null
        Engine.startClient(this, name, ip)
        refresh()
    }

    private fun joinTyped() {
        val ip = ipEdit.text.toString().trim()
        if (!Net.isIpv4(ip)) { Toast.makeText(this, "Type the host's address as shown on the host phone, e.g. 192.168.1.20", Toast.LENGTH_LONG).show(); return }
        join(ip)
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
        }
        startActivityForResult(i, 7)
    }

    @Deprecated("fine for a simple Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (requestCode == 7 && resultCode == RESULT_OK) loadFile(uri)
    }

    private fun loadFile(uri: Uri) {
        val h = Engine.host ?: return
        Toast.makeText(this, "Opening...", Toast.LENGTH_SHORT).show()
        Thread {
            var name = "audio"
            val err = try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) { val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = c.getString(i) ?: name }
                }
                h.load(uri, name.replace(Regex("[\\t\\n]"), " "))
                null
            } catch (e: Exception) { e.message ?: e.toString() }
            if (err != null) runOnUiThread {
                Toast.makeText(this, "Cannot play this file: $err", Toast.LENGTH_LONG).show()
                Engine.log("cannot play $name: $err")
            }
        }.start()
    }

    private fun loadBeeps() {
        val h = Engine.host ?: return
        Thread { h.loadBeeps() }.start()
    }

    private fun trim(delta: Int) {
        Engine.trimMs = (Engine.trimMs + delta).coerceIn(-1000, 1000)
        prefs.edit().putInt("trim", Engine.trimMs).apply()
        refresh()
    }

    // ---------------------------------------------------------------------------------- display

    private fun clock(ms: Long): String {
        if (ms < 0) return "--:--"
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun durationMs(): Long = Engine.host?.durationMs ?: Engine.client?.durationMs ?: 0

    private fun refresh() {
        val h = Engine.host
        val c = Engine.client
        val idle = h == null && c == null
        nameEdit.isEnabled = idle
        idlePanel.visibility = if (idle) View.VISIBLE else View.GONE
        hostPanel.visibility = if (h != null) View.VISIBLE else View.GONE
        clientPanel.visibility = if (c != null) View.VISIBLE else View.GONE
        sessionPanel.visibility = if (idle) View.GONE else View.VISIBLE

        if (idle) refreshIdle() else { discovery?.stop(); discovery = null }
        if (h != null) refreshHost(h)
        if (c != null) refreshClient(c)

        trimView.text = when {
            Engine.trimMs > 0 -> "This phone plays ${Engine.trimMs} ms earlier"
            Engine.trimMs < 0 -> "This phone plays ${-Engine.trimMs} ms later"
            else -> "No correction"
        }
        logView.text = Engine.logText(40)
    }

    private fun refreshIdle() {
        if (discovery == null) discovery = BeaconListener(this).also { it.start() }
        val list = discovery!!.hosts()
        val key = list.joinToString { it.ip + it.name }
        if (key != shownHosts) {
            shownHosts = key
            hostsBox.removeAllViews()
            for (f in list) hostsBox.addView(btn("Join ${f.name}  (${f.ip})") { join(f.ip) })
        }
        hostsHint.text = if (list.isEmpty()) "Looking for hosts on this network... (if none appear, type the address shown on the host)" else "Hosts found:"
    }

    private fun refreshHost(h: Host) {
        val ips = Net.localIps()
        hostStatus.text = "Hosting. Address: ${if (ips.isEmpty()) "no network!" else ips.joinToString(" or ")}\n${h.clients.size} phone(s) joined"
        playBtn.text = if (h.playing) "Pause" else "Play"
        playBtn.isEnabled = h.title.isNotEmpty()
        val pos = h.positionMs()
        nowPlaying.text = if (h.title.isEmpty()) "Nothing loaded. Pick a file or try the test beeps." else (if (h.playing) "▶ " else "❚❚ ") + h.title
        showPosition(pos, h.durationMs, true)

        val now = System.nanoTime()
        val sb = StringBuilder()
        if (h.playLocal) sb.append("• This phone: ${h.local.state}, ${"%+.1f".format(h.local.errMs)} ms, speaker latency ${"%.0f".format(h.local.latencyMs)} ms\n")
        for (k in h.clients) {
            val f = k.status.split("\t")
            sb.append("• ${k.name} (${k.ip}): ")
            if (f.size < 7 || now - k.statusAt > 4_000_000_000L) sb.append("waiting for its first report\n")
            else sb.append("${f[6]}, sync ${f[0]} ms, clock ±${f[1]} ms, buffer ${f[2]} ms, correction ${f[3]} ms\n")
        }
        if (h.clients.isEmpty()) sb.append("No phones joined yet. On the other phones: open SyncPlay, same Wi-Fi or this phone's hotspot, tap Join.")
        devicesView.text = sb.toString().trimEnd()
    }

    private fun refreshClient(c: Client) {
        val m = c.clockModel()
        val p = c.player
        val sb = StringBuilder()
        sb.append(if (c.connected) "Connected to ${c.hostName} (${c.hostIp})" else "Connecting to ${c.hostIp}... (same Wi-Fi? host still hosting?)").append('\n')
        if (m == null || m.n < 8) sb.append("Clock: measuring...\n")
        else sb.append("Clock: ±%.1f ms (round trip %.1f ms, drift %+.1f ppm)\n".format(m.errMs, m.minRtt / 1e6, m.driftPpm))
        sb.append("Playback: ${p.state}\n")
        if (p.state.startsWith("playing")) {
            sb.append("Sync error %+.1f ms · buffer %.1f s · speaker latency %.0f ms%s".format(
                p.errMs, p.bufferMs / 1000, p.latencyMs, if (p.timestamps) "" else " (estimated)"))
            if (p.resyncs > 0) sb.append(" · re-aligned ${p.resyncs}×")
        }
        clientStatus.text = sb.toString().trimEnd()
        nowPlaying.text = if (c.title.isEmpty()) "Waiting for the host to play something" else (if (c.hostPlaying) "▶ " else "❚❚ ") + c.title
        showPosition(c.positionMs(), c.durationMs, false)
    }

    private fun showPosition(pos: Long, dur: Long, canSeek: Boolean) {
        seek.visibility = if (dur > 0) View.VISIBLE else View.GONE
        seek.isEnabled = canSeek
        if (dur > 0) {
            seek.max = (dur / 1000).toInt()
            if (!dragging) seek.progress = (pos / 1000).toInt()
        }
        if (!dragging) posView.text = if (dur > 0) clock(pos) + " / " + clock(dur) else if (pos > 0) clock(pos) else ""
    }
}
