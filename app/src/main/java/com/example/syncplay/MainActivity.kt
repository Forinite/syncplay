package com.example.syncplay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

class MainActivity : Activity() {
    private enum class Page { MAIN, DELAY, LOG }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences
    private lateinit var ui: Ui
    private var discovery: BeaconListener? = null
    private var dragging = false
    private var shownHosts: String? = null
    private var page = Page.MAIN

    // pages
    private lateinit var homePage: View
    private lateinit var hostPage: View
    private lateinit var clientPage: View
    private lateinit var delayPage: View
    private lateinit var logPage: View

    // home
    private lateinit var nameEdit: EditText
    private lateinit var searchBadge: Ui.Badge
    private lateinit var hostsBox: LinearLayout
    private lateinit var searchingCard: View
    private lateinit var ipEdit: EditText
    private lateinit var ipBox: View
    private lateinit var ipError: TextView

    // host
    private lateinit var hostAddress: TextView
    private lateinit var hostBadge: Ui.Badge
    private lateinit var pickCard: View
    private lateinit var hostPlayer: Player
    private lateinit var playBtn: ImageView
    private lateinit var beepsBtn: View
    private lateinit var playLocalSwitch: Switch
    private lateinit var phoneCount: TextView
    private lateinit var localRow: Ui.ItemRow
    private lateinit var noPhones: View
    private lateinit var phonesBox: LinearLayout
    private val phoneRows = LinkedHashMap<Host.Conn, Ui.ItemRow>()

    // joined phone
    private lateinit var clientTitle: TextView
    private lateinit var clientAddress: TextView
    private lateinit var clientBadge: Ui.Badge
    private lateinit var clientHint: View
    private lateinit var clientPlayer: Player
    private lateinit var syncCard: View
    private lateinit var syncValue: TextView
    private lateinit var syncBadge: Ui.Badge
    private lateinit var clockStat: TextView
    private lateinit var bufferStat: TextView
    private lateinit var latencyStat: TextView
    private lateinit var realignStat: TextView

    // delay and log
    private val delayRows = ArrayList<Ui.ItemRow>()
    private lateinit var trimValue: TextView
    private lateinit var trimText: TextView
    private lateinit var delayBeeps: View
    private lateinit var logView: TextView

    private val refresher = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 250) }
    }

    /** The title, state line and position bar of the player card. */
    private class Player(val card: LinearLayout, val title: TextView, val state: TextView, val seek: SeekBar, val pos: TextView, val dur: TextView, val times: View)

    // ---------------------------------------------------------------------------------- pages

    private fun dp(v: Number) = ui.dp(v)
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val match = ViewGroup.LayoutParams.MATCH_PARENT

    private fun page(bar: View, content: View) = ui.column().apply {
        addView(bar, ui.top(0, 56))
        addView(ScrollView(this@MainActivity).apply {
            isFillViewport = true
            content.setPadding(dp(20), dp(12), dp(20), dp(24))
            addView(content)
        }, LinearLayout.LayoutParams(match, 0, 1f))
    }

    private fun mainBar() = ui.row().apply {
        setPadding(dp(20), 0, dp(8), 0)
        addView(ImageView(this@MainActivity).apply { setImageResource(R.drawable.ic_logo) }, LinearLayout.LayoutParams(dp(32), dp(32)))
        addView(ui.text(getString(R.string.app_name), 20f, 700), ui.share(10))
        addView(ui.iconButton(R.drawable.ic_share, "Share log", C.mute, ui.shape(C.surface, 20), 40, 48) { shareLog() })
    }

    private fun backBar(title: String, vararg actions: View) = ui.row().apply {
        setPadding(dp(8), 0, dp(8), 0)
        addView(ui.iconButton(R.drawable.ic_back, "Back", C.text, ui.shape(C.surface, 20), 40, 48) { show(Page.MAIN) })
        addView(ui.text(title, 20f, 700), ui.share(8))
        for (a in actions) addView(a)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        prefs = getSharedPreferences("syncplay", Context.MODE_PRIVATE)
        Engine.trimMs = prefs.getInt("trim", 0)
        ui = Ui(this)

        homePage = buildHome()
        hostPage = buildHost()
        clientPage = buildClient()
        delayPage = buildDelay()
        logPage = buildLog()
        val root = FrameLayout(this).apply { setBackgroundColor(C.bg); isFocusableInTouchMode = true }
        for (p in listOf(homePage, hostPage, clientPage, delayPage, logPage)) {
            p.visibility = View.GONE
            root.addView(p, FrameLayout.LayoutParams(match, match))
        }
        setContentView(root)
        refresh()

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun field(icon: Int, hint: String, value: String?) = EditText(this).apply {
        ui.style(this, 15f, 500)
        background = null
        setTextColor(C.text); setHintTextColor(C.faint)
        this.hint = hint
        setSingleLine()
        setText(value)
        imeOptions = EditorInfo.IME_ACTION_DONE
        setPadding(0, 0, 0, 0)
    }.let { edit ->
        val box = ui.row().apply {
            background = ui.shape(C.input, 14, C.line)
            setPadding(dp(14), 0, dp(14), 0)
            addView(ui.icon(icon, C.mute), LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(edit, LinearLayout.LayoutParams(0, match, 1f).apply { marginStart = dp(10) })
        }
        Pair(edit, box)
    }

    private fun buildHome(): View {
        val c = ui.column()
        c.addView(ui.text("Play music on every phone at once", 26f, 700))
        c.addView(ui.text("Same Wi-Fi or the host's hotspot. No internet needed.", 14f, 400, C.mute), ui.top(6))

        c.addView(ui.text("THIS PHONE'S NAME", 12f, 600, C.mute).apply { letterSpacing = 0.06f }, ui.top(18))
        val (name, nameBox) = field(R.drawable.ic_phone, "This phone's name", prefs.getString("name", Build.MODEL))
        nameEdit = name
        nameBox.addView(ui.icon(R.drawable.ic_edit, C.mute).apply { setOnClickListener { focus(nameEdit) } }, LinearLayout.LayoutParams(dp(20), dp(20)))
        c.addView(nameBox, ui.top(8, 52))

        // host card
        val card = ui.column().apply {
            setPadding(dp(20), dp(20), dp(20), dp(18))
            ui.tappable(this, ui.GlowCard()) { startHost() }
            contentDescription = "Host a session"
        }
        card.addView(ui.row().apply {
            addView(ui.tile(R.drawable.ic_broadcast, C.text, ui.shape(C.glass, 14), 44, 24))
            addView(View(context), ui.share())
            addView(ui.tile(R.drawable.ic_chevron, C.text, ui.shape(C.glass, 18), 36))
        })
        card.addView(ui.text("Host a session", 18f, 700), ui.top(12))
        card.addView(ui.text("Play music or video from this phone", 13f, 400, C.onBlue))
        c.addView(card, ui.top(18))

        searchBadge = ui.Badge().apply { set("Searching", C.blue, C.tint) }
        c.addView(ui.row().apply { addView(ui.text("Join a host", 17f, 700), ui.share()); addView(searchBadge.view) }, ui.top(22))
        hostsBox = ui.column()
        c.addView(hostsBox, ui.top(4))
        searchingCard = emptyCard(R.drawable.ic_search, "Looking for hosts", "On the other phone, open echo and tap Host a session.")
        c.addView(searchingCard, ui.top(8))

        c.addView(ui.text("Not listed? Type the address shown on the host", 13f, 400, C.mute), ui.top(18))
        val (ip, box) = field(R.drawable.ic_link, "192.168.1.24", prefs.getString("lastIp", ""))
        ipEdit = ip; ipBox = box
        ipEdit.contentDescription = "Host address"
        ipEdit.inputType = InputType.TYPE_CLASS_PHONE
        ui.style(ipEdit, 15f, 500)
        ipEdit.setOnEditorActionListener { _, _, _ -> joinTyped(); true }
        ipEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { if (ipError.visibility == View.VISIBLE) showIpError(false) }
        })
        ipError = ui.text("Type all four numbers, like 192.168.1.24", 12f, 500, C.err).apply { visibility = View.GONE }
        c.addView(ui.row().apply {
            addView(ipBox, ui.share(0, 52))
            addView(ui.button("Join", null, C.text, ui.shape(C.input, 14, C.line)) { joinTyped() }, LinearLayout.LayoutParams(dp(96), dp(52)).apply { marginStart = dp(8) })
        }, ui.top(8))
        c.addView(ipError, ui.top(6))
        return page(mainBar(), c)
    }

    private fun emptyCard(icon: Int?, title: String, text: String) = ui.card(16, 18).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        if (icon != null) addView(ui.tile(icon, C.blue, ui.shape(C.tint, 14), 44))
        addView(ui.text(title, 15f, 600).apply { gravity = Gravity.CENTER }, ui.top(if (icon != null) 10 else 0))
        addView(ui.text(text, 12f, 400, C.mute).apply { gravity = Gravity.CENTER }, ui.top(4))
    }

    private fun sessionCard(icon: Int, title: TextView, sub: TextView, badge: Ui.Badge) = ui.row().apply {
        background = ui.shape(C.surface, 16, C.line)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        addView(ui.tile(icon, C.blue, ui.shape(C.tint, 14), 44))
        addView(ui.column().apply { addView(title); addView(sub, ui.top(2)) }, ui.share(12).apply { marginEnd = dp(8) })
        addView(badge.view)
    }

    private fun player(canSeek: Boolean): Player {
        val title = ui.oneLine(ui.text("", 16f, 700))
        val state = ui.oneLine(ui.text("", 13f, 400, C.mute))
        val pos = ui.text("", 12f, 500, C.mute)
        val dur = ui.text("", 12f, 500, C.mute).apply { gravity = Gravity.END }
        val seek = SeekBar(this).apply {
            fun bar(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(2).toFloat() }
            progressDrawable = LayerDrawable(arrayOf(bar(C.line), ClipDrawable(bar(C.blue), Gravity.START, ClipDrawable.HORIZONTAL))).apply {
                setId(0, android.R.id.background); setId(1, android.R.id.progress)
                for (i in 0..1) { setLayerHeight(i, dp(4)); setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL) }
            }
            contentDescription = "Position"
            splitTrack = false
            background = null
            if (canSeek) {
                thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(C.text); setSize(dp(14), dp(14)) }
                thumbOffset = 0
                setPadding(0, dp(10), 0, dp(10))
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) pos.text = clock(p * 1000L) }
                    override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
                    override fun onStopTrackingTouch(s: SeekBar) { dragging = false; Engine.host?.seek(s.progress * 1000L) }
                })
            } else {
                thumb = null
                setPadding(0, dp(10), 0, dp(10))
                setOnTouchListener { _, _ -> true }
                isFocusable = false
            }
        }
        val times = ui.row().apply { addView(pos, ui.share()); addView(dur, ui.share()) }
        val card = ui.card(20, 20)
        card.addView(ui.row().apply {
            addView(ui.tile(R.drawable.ic_music, C.text, ui.gradient(16), 56, 24))
            addView(ui.column().apply { addView(title); addView(state, ui.top(2)) }, ui.share(14))
        })
        card.addView(seek, ui.top(10))
        card.addView(times)
        return Player(card, title, state, seek, pos, dur, times)
    }

    private fun buildHost(): View {
        val c = ui.column()
        hostAddress = ui.text("", 13f, 400, C.mute)
        hostBadge = ui.Badge()
        c.addView(sessionCard(R.drawable.ic_broadcast, ui.text("Hosting", 15f, 600), hostAddress, hostBadge))

        pickCard = ui.card(20, 20).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ui.tile(R.drawable.ic_music, C.text, ui.gradient(16), 56, 24))
            addView(ui.text("Pick something to play", 17f, 700).apply { gravity = Gravity.CENTER }, ui.top(12))
            addView(ui.text("Music files, or the sound of a video", 13f, 400, C.mute).apply { gravity = Gravity.CENTER }, ui.top(4))
            addView(ui.row().apply {
                addView(ui.button("Pick file", R.drawable.ic_folder, C.text, ui.gradient(14)) { pickFile() }, ui.share(0, 52))
                addView(ui.button("Test beeps", R.drawable.ic_beeps, C.text, ui.shape(C.input, 14, C.line)) { loadBeeps() }, ui.share(8, 52))
            }, ui.top(20))
        }
        c.addView(pickCard, ui.top(16))

        hostPlayer = player(true)
        playBtn = ui.iconButton(R.drawable.ic_play, "Play", C.text, ui.gradient(32), 64, 64, 24) { Engine.host?.let { if (it.playing) it.pause() else it.play() }; refresh() }
        hostPlayer.card.addView(ui.row().apply {
            gravity = Gravity.CENTER
            addView(ui.iconButton(R.drawable.ic_stop, "Stop", C.text, ui.shape(C.input, 24), 48) { Engine.host?.stop(); refresh() })
            addView(playBtn.apply { (layoutParams as LinearLayout.LayoutParams).setMargins(dp(24), 0, dp(24), 0) })
            addView(ui.iconButton(R.drawable.ic_folder, "Pick another file", C.text, ui.shape(C.input, 24), 48) { pickFile() })
        }, ui.top(14))
        c.addView(hostPlayer.card, ui.top(16))
        beepsBtn = ui.button("Test beeps", R.drawable.ic_beeps, C.text, ui.shape(C.input, 14, C.line)) { loadBeeps() }
        c.addView(beepsBtn, ui.top(12, 48))

        playLocalSwitch = Switch(this).apply {
            text = "Also play on this phone"
            ui.style(this, 15f, 500)
            setTextColor(C.text)
            isChecked = Engine.host?.playLocal ?: true
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(C.text, C.mute))
            trackTintList = ColorStateList(states, intArrayOf(C.blue, C.faint))
            setOnCheckedChangeListener { _, on -> Engine.host?.setPlayLocal(on) }
        }
        c.addView(ui.row().apply {
            background = ui.shape(C.surface, 16, C.line)
            setPadding(dp(16), 0, dp(14), 0)
            addView(ui.icon(R.drawable.ic_speaker, C.mute), LinearLayout.LayoutParams(dp(20), dp(20)))
            addView(playLocalSwitch, LinearLayout.LayoutParams(0, match, 1f).apply { marginStart = dp(12) })
        }, ui.top(12, 56))

        phoneCount = ui.text("", 13f, 500, C.mute)
        c.addView(ui.row().apply { addView(ui.text("Joined phones", 17f, 700), ui.share()); addView(phoneCount) }, ui.top(24))
        localRow = ui.ItemRow(R.drawable.ic_speaker, C.blue, C.tint).apply { title.text = "This phone" }
        c.addView(localRow.view, ui.top(12))
        phonesBox = ui.column()
        c.addView(phonesBox)
        noPhones = emptyCard(null, "No phones joined yet", "On each phone, open echo on the same Wi-Fi or this hotspot, then tap this phone.")
        c.addView(noPhones, ui.top(8))
        addFooter(c, "End session")
        return page(mainBar(), c)
    }

    private fun stat(parent: LinearLayout, label: String, gap: Int): TextView {
        val v = ui.text("", 15f, 600)
        parent.addView(ui.column().apply {
            background = ui.shape(C.input, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(ui.text(label, 12f, 400, C.mute))
            addView(v, ui.top(2))
        }, ui.share(gap))
        return v
    }

    private fun buildClient(): View {
        val c = ui.column()
        clientTitle = ui.oneLine(ui.text("", 15f, 600))
        clientAddress = ui.text("", 13f, 400, C.mute)
        clientBadge = ui.Badge()
        c.addView(sessionCard(R.drawable.ic_link, clientTitle, clientAddress, clientBadge))
        clientHint = emptyCard(R.drawable.ic_search, "Can't reach the host yet", "Check that both phones are on the same Wi-Fi or the host's hotspot, and that the host is still hosting. echo keeps trying.")
        c.addView(clientHint, ui.top(16))
        clientPlayer = player(false)
        c.addView(clientPlayer.card, ui.top(16))

        syncValue = ui.text("", 32f, 700)
        syncBadge = ui.Badge()
        syncCard = ui.card(20, 20).apply {
            addView(ui.row().apply { addView(ui.text("Sync with host", 13f, 500, C.mute), ui.share()); addView(syncBadge.view) })
            addView(syncValue, ui.top(6))
            val r1 = ui.row(); val r2 = ui.row()
            clockStat = stat(r1, "Clock", 0); bufferStat = stat(r1, "Buffer", 8)
            latencyStat = stat(r2, "Speaker latency", 0); realignStat = stat(r2, "Re-aligned", 8)
            addView(r1, ui.top(14)); addView(r2, ui.top(8))
        }
        c.addView(syncCard, ui.top(12))
        addFooter(c, "Leave session")
        return page(mainBar(), c)
    }

    /** Speaker delay, log and leave: the same on the host and on joined phones. */
    private fun addFooter(c: LinearLayout, leave: String) {
        val delay = ui.ItemRow(R.drawable.ic_timer, C.mute, C.input).chevron().onClick { show(Page.DELAY) }
        delay.title.text = "Speaker delay"
        delayRows.add(delay)
        c.addView(delay.view, ui.top(24))
        val log = ui.ItemRow(R.drawable.ic_log, C.mute, C.input).chevron().onClick { show(Page.LOG) }
        log.title.text = "Session log"; log.sub.text = "What happened, to share if something goes wrong"
        c.addView(log.view, ui.top(8))
        c.addView(ui.button(leave, R.drawable.ic_leave, C.err, ui.shape(C.errTint, 14)) { Engine.stop(this); refresh() }, ui.top(16, 52))
    }

    private fun buildDelay(): View {
        val c = ui.column()
        c.addView(ui.text("If this phone sounds early or late, shift it until every phone clicks together.", 14f, 400, C.mute))
        trimValue = ui.text("", 40f, 700).apply { gravity = Gravity.CENTER }
        trimText = ui.text("", 13f, 400, C.mute).apply { gravity = Gravity.CENTER }
        c.addView(ui.card(20, 20).apply {
            addView(trimValue, ui.top(0)); addView(trimText, ui.top(2))
            addView(ui.row().apply {
                for ((i, d) in listOf(-10, -1, 1, 10).withIndex())
                    addView(ui.button(if (d > 0) "+$d" else "\u2212${-d}", null, C.text, ui.shape(C.input, 14, C.line)) { trim(d) }, ui.share(if (i == 0) 0 else 8, 52))
            }, ui.top(18))
            addView(ui.button("Reset to 0", null, C.mute, ui.shape(C.surface, 14)) { trim(-Engine.trimMs) }, ui.top(8, 48))
        }, ui.top(16))
        delayBeeps = ui.button("Play test beeps", R.drawable.ic_beeps, C.text, ui.gradient(14)) { loadBeeps() }
        c.addView(delayBeeps, ui.top(16, 52))
        c.addView(ui.text("How to set it", 17f, 700), ui.top(24))
        val steps = listOf(
            "Play the test beeps on the host and stand between two phones.",
            "One click means they match. Two clicks mean one phone is late.",
            "Press + on the late phone, or \u2212 on the early one, until you hear one click.")
        for ((i, s) in steps.withIndex()) c.addView(ui.row().apply {
            addView(ui.text("${i + 1}", 13f, 700, C.blue).apply { gravity = Gravity.CENTER; background = ui.shape(C.tint, 14) }, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(ui.text(s, 13f, 400, C.mute), ui.share(12))
        }, ui.top(12))
        c.addView(ui.text("Bluetooth speakers and headphones usually need +100 to +250 ms.", 13f, 500, C.warn).apply {
            background = ui.shape(C.warnTint, 14); setPadding(dp(14), dp(12), dp(14), dp(12))
        }, ui.top(16))
        return page(backBar("Speaker delay"), c)
    }

    private fun buildLog(): View {
        logView = ui.text("", 11f, 400, C.mute).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        val c = ui.column()
        c.addView(ui.card(16, 14).apply { addView(logView) })
        return page(backBar("Session log", ui.iconButton(R.drawable.ic_share, "Share log", C.mute, ui.shape(C.surface, 20), 40, 48) { shareLog() }), c)
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refresher)
        discovery?.stop(); discovery = null
    }

    @Deprecated("fine for a simple Activity")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (page != Page.MAIN) show(Page.MAIN) else super.onBackPressed()
    }

    // ---------------------------------------------------------------------------------- actions

    private fun show(p: Page) { page = p; refresh() }

    private fun focus(e: EditText) {
        e.requestFocus(); e.setSelection(e.text.length)
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(e, 0)
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(nameEdit.windowToken, 0)
    }

    private fun shareLog() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, Engine.logText()) }, "Share log"))
    }

    private fun myName(): String {
        val n = nameEdit.text.toString().replace(Regex("[\\t\\n]"), " ").trim().take(24).ifEmpty { Build.MODEL }
        prefs.edit().putString("name", n).apply()
        return n
    }

    private fun startHost() {
        val name = myName()
        hideKeyboard()
        discovery?.stop(); discovery = null
        Thread {
            val err = try { Engine.startHost(this, name); null } catch (e: Exception) { e.message ?: e.toString() }
            runOnUiThread {
                if (err != null) {
                    Engine.stop(this)
                    Toast.makeText(this, "Could not start hosting: $err", Toast.LENGTH_LONG).show()
                    Engine.log("host start failed: $err")
                } else playLocalSwitch.isChecked = true
                refresh()
            }
        }.start()
    }

    private fun join(ip: String) {
        val name = myName()
        hideKeyboard()
        prefs.edit().putString("lastIp", ip).apply()
        discovery?.stop(); discovery = null
        Engine.startClient(this, name, ip)
        refresh()
    }

    private fun joinTyped() {
        val ip = ipEdit.text.toString().trim()
        if (Net.isIpv4(ip)) join(ip) else showIpError(true)
    }

    private fun showIpError(on: Boolean) {
        ipError.visibility = if (on) View.VISIBLE else View.GONE
        ipBox.background = if (on) ui.shape(C.input, 14, C.err, 1.5f) else ui.shape(C.input, 14, C.line)
        if (on) ipError.announceForAccessibility(ipError.text)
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

    private fun visible(v: View, on: Boolean) { v.visibility = if (on) View.VISIBLE else View.GONE }

    private fun signed(ms: Double) = when {
        abs(ms) < 0.05 -> "0.0 ms"
        ms > 0 -> "+%.1f ms".format(ms)
        else -> "\u2212%.1f ms".format(-ms)
    }

    private fun trimLabel(ms: Int) = when {
        ms > 0 -> "Plays $ms ms earlier"
        ms < 0 -> "Plays ${-ms} ms later"
        else -> "No correction"
    }

    private fun inSync(state: String, errMs: Double) = state == "playing" && abs(errMs) < 5

    /** Player states as shown to people. */
    private fun friendly(state: String, errMs: Double) = when {
        state == "playing" -> if (abs(errMs) < 5) "In sync" else "Catching up"
        state.startsWith("playing") -> "Waiting for audio"
        state == "idle" || state == "stopped" -> "Ready"
        else -> state.replaceFirstChar { it.uppercase() }
    }

    private fun refresh() {
        val h = Engine.host
        val c = Engine.client
        val idle = h == null && c == null
        if (idle) page = Page.MAIN
        visible(homePage, idle)
        visible(hostPage, page == Page.MAIN && h != null)
        visible(clientPage, page == Page.MAIN && h == null && c != null)
        visible(delayPage, page == Page.DELAY)
        visible(logPage, page == Page.LOG)

        if (idle) refreshHome() else { discovery?.stop(); discovery = null }
        if (h != null) refreshHost(h) else if (phoneRows.isNotEmpty()) { phoneRows.clear(); phonesBox.removeAllViews() }
        if (c != null) refreshClient(c)

        val t = Engine.trimMs
        for (r in delayRows) r.sub.text = trimLabel(t)
        trimValue.text = if (t > 0) "+$t ms" else if (t < 0) "\u2212${-t} ms" else "0 ms"
        trimText.text = trimLabel(t)
        visible(delayBeeps, h != null)
        if (page == Page.LOG) {
            val s = Engine.logText(100)
            if (s != logView.text.toString() && !logView.hasSelection()) logView.text = s
        }
    }

    private fun refreshHome() {
        if (discovery == null) discovery = BeaconListener(this).also { it.start() }
        val list = discovery!!.hosts()
        val key = list.joinToString("\n") { "${it.ip}\t${it.name}\t${it.playing}" }
        if (key != shownHosts) {
            shownHosts = key
            hostsBox.removeAllViews()
            for (f in list) {
                val r = ui.ItemRow(R.drawable.ic_phone, C.blue, C.tint).chevron().onClick { join(f.ip) }
                r.title.text = f.name
                r.sub.text = f.ip + when (f.playing) { true -> "  \u00B7  Playing"; false -> "  \u00B7  Idle"; null -> "" }
                r.view.contentDescription = "Join ${f.name}"
                hostsBox.addView(r.view, ui.top(8))
            }
        }
        visible(searchingCard, list.isEmpty())
    }

    private fun refreshHost(h: Host) {
        val ips = Net.localIps()
        hostAddress.text = if (ips.isEmpty()) "No network. Join Wi-Fi or turn on the hotspot." else ips.joinToString("\n")
        hostAddress.setTextColor(if (ips.isEmpty()) C.err else C.mute)
        val phones = h.clients.toList()
        val n = phones.size
        val count = if (n == 1) "1 phone" else "$n phones"
        if (n > 0) hostBadge.set(count, C.ok, C.okTint) else hostBadge.set(count, C.mute, C.input)
        phoneCount.text = if (n > 0) "$n" else ""

        val loaded = h.title.isNotEmpty()
        visible(pickCard, !loaded)
        visible(hostPlayer.card, loaded)
        visible(beepsBtn, loaded)
        hostPlayer.title.text = h.title
        val devices = n + (if (h.playLocal) 1 else 0)
        hostPlayer.state.text = if (!h.playing) "Paused" else if (devices == 1) "Playing on 1 phone" else "Playing on $devices phones"
        val label = if (h.playing) "Pause" else "Play"
        if (playBtn.contentDescription != label || playBtn.tag == null) {
            playBtn.contentDescription = label; playBtn.tag = label
            playBtn.setImageResource(if (h.playing) R.drawable.ic_pause else R.drawable.ic_play)
        }
        showPosition(hostPlayer, h.positionMs(), h.durationMs)

        visible(localRow.view, h.playLocal && loaded)
        localRow.sub.text = "${friendly(h.local.state, h.local.errMs)} \u00B7 speaker latency ${"%.0f".format(h.local.latencyMs)} ms"
        showSync(localRow.value, h.local.state, h.local.errMs)

        if (phoneRows.keys.toList() != phones) {
            phoneRows.keys.retainAll(phones.toSet())
            for (k in phones) phoneRows.getOrPut(k) { ui.ItemRow(R.drawable.ic_phone, C.blue, C.tint) }
            phonesBox.removeAllViews()
            for (k in phones) phonesBox.addView(phoneRows.getValue(k).view, ui.top(8))
        }
        val now = System.nanoTime()
        for (k in phones) {
            val r = phoneRows.getValue(k)
            r.title.text = k.name
            // syncErrMs, clockErrMs, bufferMs, trimMs, latencyMs, realigns, state
            val f = k.status.split("\t")
            if (f.size < 7 || now - k.statusAt > 4_000_000_000L) {
                r.sub.text = "${k.ip} \u00B7 waiting for its first report"
                r.value.text = ""
                continue
            }
            val err = f[0].toDoubleOrNull() ?: 0.0
            r.sub.text = buildString {
                append(friendly(f[6], err)).append(" \u00B7 clock \u00B1${f[1]} ms")
                if (f[6].startsWith("playing")) append(" \u00B7 buffer ${f[2]} ms")
                if (f[3] != "0") append(" \u00B7 correction ${f[3]} ms")
            }
            showSync(r.value, f[6], err)
        }
        visible(noPhones, n == 0)
    }

    private fun showSync(v: TextView, state: String, errMs: Double) {
        v.text = if (state == "playing") signed(errMs) else ""
        v.setTextColor(if (inSync(state, errMs)) C.ok else C.warn)
    }

    private fun refreshClient(c: Client) {
        val m = c.clockModel()
        val p = c.player
        clientTitle.text = c.hostName
        clientAddress.text = c.hostIp
        if (c.connected) clientBadge.set("Connected", C.ok, C.okTint) else clientBadge.set("Connecting", C.warn, C.warnTint)
        visible(clientHint, !c.connected)
        visible(clientPlayer.card, c.connected)
        visible(syncCard, c.connected)
        if (!c.connected) return

        val waiting = c.title.isEmpty()
        clientPlayer.title.text = if (waiting) "Waiting for the host" else c.title
        clientPlayer.state.text = if (waiting) "Music starts here when the host plays" else if (c.hostPlaying) "Playing from ${c.hostName}" else "Paused by the host"
        showPosition(clientPlayer, c.positionMs(), c.durationMs)

        val playing = p.state.startsWith("playing")
        val measured = m != null && m.n >= 8
        syncValue.text = if (p.state == "playing") signed(p.errMs) else if (measured) "Ready" else "Measuring"
        when {
            playing && inSync(p.state, p.errMs) -> syncBadge.set("In sync", C.ok, C.okTint)
            playing -> syncBadge.set(friendly(p.state, p.errMs), C.warn, C.warnTint)
            !measured -> syncBadge.set("Measuring clock", C.warn, C.warnTint)
            else -> syncBadge.set(friendly(p.state, p.errMs), C.mute, C.input)
        }
        clockStat.text = if (m != null && measured) "\u00B1%.1f ms".format(m.errMs) else "\u2013"
        bufferStat.text = if (playing) "%.1f s".format(p.bufferMs / 1000) else "\u2013"
        latencyStat.text = if (playing) (if (p.timestamps) "%.0f ms" else "~%.0f ms").format(p.latencyMs) else "\u2013"
        realignStat.text = "${p.resyncs}\u00D7"
    }

    private fun showPosition(v: Player, pos: Long, dur: Long) {
        visible(v.seek, dur > 0)
        visible(v.times, dur > 0 || pos > 0)
        if (dur > 0) {
            v.seek.max = (dur / 1000).toInt()
            if (!dragging) v.seek.progress = (pos / 1000).toInt()
        }
        if (!dragging) v.pos.text = clock(pos)
        v.dur.text = if (dur > 0) clock(dur) else ""
    }
}
