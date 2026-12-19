package com.example.syncplay

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

object Net {
    /** This phone's addresses on local networks (Wi-Fi, and its own hotspot if it runs one). */
    fun localIps(): List<String> {
        val out = ArrayList<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) if (a is Inet4Address && a.isSiteLocalAddress) a.hostAddress?.let { out.add(it) }
            }
        } catch (_: Exception) {}
        return out
    }

    fun broadcastTargets(): Set<String> {
        val t = HashSet<String>()
        t.add("255.255.255.255")
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.hostAddress?.let { t.add(it) }
            }
        } catch (_: Exception) {}
        return t
    }

    private val ipv4 = Regex("^((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)$")
    fun isIpv4(s: String) = ipv4.matches(s)
}

/** Host side: says "I am a SyncPlay host" on the local network once a second. */
class BeaconSender(private val name: String, private val playing: () -> Boolean) {
    @Volatile private var running = false

    fun start() {
        running = true
        Thread({
            val sock = try { DatagramSocket().apply { broadcast = true } } catch (_: Exception) { return@Thread }
            while (running) {
                val msg = "${Proto.BEACON_MAGIC}\t$name\t${Proto.TCP_PORT}\t${if (playing()) 1 else 0}".toByteArray(Charsets.UTF_8)
                for (t in Net.broadcastTargets()) {
                    try { sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), Proto.BEACON_PORT)) } catch (_: Exception) {}
                }
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
            sock.close()
        }, "beacon-tx").start()
    }

    fun stop() { running = false }
}

/** Join screen: lists hosts heard on the local network. */
class BeaconListener(private val ctx: Context) {
    /** [playing] is null when the host runs an older version that does not say. */
    class Found(val ip: String, val name: String, @Volatile var lastSeen: Long, @Volatile var playing: Boolean?)

    private val found = ConcurrentHashMap<String, Found>()
    @Volatile private var running = false
    private var sock: DatagramSocket? = null
    private var mcast: WifiManager.MulticastLock? = null

    fun start() {
        if (running) return
        running = true
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mcast = wm.createMulticastLock("syncplay-discovery").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
        Thread({
            val s = try {
                DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(Proto.BEACON_PORT)); soTimeout = 1000 }
            } catch (e: Exception) { Engine.log("discovery unavailable: ${e.message}"); return@Thread }
            sock = s
            val buf = ByteArray(512)
            val mine = Net.localIps().toSet()
            while (running) {
                try {
                    val pk = DatagramPacket(buf, buf.size)
                    s.receive(pk)
                    val p = String(pk.data, 0, pk.length, Charsets.UTF_8).split("\t")
                    val ip = pk.address.hostAddress ?: continue
                    if (p.size >= 3 && p[0] == Proto.BEACON_MAGIC && ip !in mine) {
                        val now = System.nanoTime()
                        val playing = p.getOrNull(3)?.let { it == "1" }
                        found[ip]?.let { it.lastSeen = now; it.playing = playing } ?: run { found[ip] = Found(ip, p[1], now, playing) }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) { if (!running) break }
            }
            s.close()
        }, "beacon-rx").start()
    }

    fun stop() {
        running = false
        try { sock?.close() } catch (_: Exception) {}
        try { mcast?.release() } catch (_: Exception) {}
        mcast = null
    }

    fun hosts(): List<Found> {
        val now = System.nanoTime()
        return found.values.filter { now - it.lastSeen < 4_000_000_000L }.sortedBy { it.name }
    }
}
