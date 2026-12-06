package com.example.syncplay

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue

/**
 * Link to PCs over the local network (Wi-Fi/LAN). PCs cannot use Nearby Connections, so they talk to the
 * phones through this: TCP frames (4-byte length + the same bytes a Nearby payload would carry) plus UDP
 * broadcast beacons so devices find each other. All callbacks arrive on background threads.
 */
class LanLink(
    private val ctx: Context,
    private val identity: () -> Array<String>,          // id, group, name
    private val listener: Listener
) {
    interface Listener {
        fun onIdentity(c: Conn, id: String, group: String, name: String, kind: String)
        fun onFrame(c: Conn, data: ByteArray, arrivalNanos: Long)
        fun onDown(c: Conn)
        fun onBeacon(id: String, group: String, name: String, host: String, port: Int, kind: String)
    }

    private class Item(val data: ByteArray?, val done: (() -> Unit)?)

    class Conn(val sock: Socket, private val listener: Listener) {
        @Volatile var ep: String? = null
        @Volatile var alive = true
        private val q = LinkedBlockingQueue<Item>()
        private val wlock = Any()

        fun start() {
            Thread { reader() }.start()
            Thread { writer() }.start()
        }

        fun send(data: ByteArray, done: (() -> Unit)? = null) { if (alive) q.put(Item(data, done)) }

        private fun write(data: ByteArray) {
            synchronized(wlock) {
                val o = sock.getOutputStream()
                val n = data.size
                o.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
                o.write(data)
                o.flush()
            }
        }

        private fun reader() {
            try {
                val inp = DataInputStream(sock.getInputStream().buffered())
                while (alive) {
                    val n = inp.readInt()
                    if (n < 0 || n > (1 shl 20)) throw IOException("bad frame")
                    val buf = ByteArray(n)
                    inp.readFully(buf)
                    val t1 = SystemClock.elapsedRealtimeNanos()           // arrival time, for accurate clock sync
                    val head = if (n in 5..64) String(buf, 0, 5) else ""
                    if (head == "PING|") {                                // answered at once from this thread
                        val p = String(buf).split("|")
                        write("PONG|${p[1]}|${p[2]}|$t1|${SystemClock.elapsedRealtimeNanos()}".toByteArray())
                    } else if (n > 3 && buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '|'.code.toByte()) {
                        val p = String(buf).split("|")
                        listener.onIdentity(this, p[1], p[2], p[3], p.getOrElse(4) { "?" })
                    } else listener.onFrame(this, buf, t1)
                }
            } catch (_: Exception) {}
            close()
        }

        private fun writer() {
            try {
                while (alive) {
                    val it = q.take()
                    val d = it.data ?: break
                    write(d)
                    it.done?.invoke()
                }
            } catch (_: Exception) {}
            close()
        }

        fun close() {
            if (!alive) return
            alive = false
            try { sock.close() } catch (_: Exception) {}
            q.put(Item(null, null))
            listener.onDown(this)
        }
    }

    @Volatile private var alive = false
    private var srv: ServerSocket? = null
    private var mcast: WifiManager.MulticastLock? = null
    var port = 0
        private set

    fun start() {
        alive = true
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            mcast = wm.createMulticastLock("syncplay").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {}
        val s = ServerSocket(0)
        srv = s
        port = s.localPort
        Thread {
            while (alive) {
                try { makeConn(s.accept()) } catch (_: Exception) { break }
            }
        }.start()
        Thread { beaconTx() }.start()
        Thread { beaconRx() }.start()
    }

    fun stop() {
        alive = false
        try { srv?.close() } catch (_: Exception) {}
        try { mcast?.release() } catch (_: Exception) {}
    }

    fun connect(host: String, port: Int): Conn {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000)
        return makeConn(s)
    }

    private fun makeConn(s: Socket): Conn {
        try { s.tcpNoDelay = true } catch (_: Exception) {}
        val c = Conn(s, listener)
        val id = identity()
        c.send("ID|${id[0]}|${id[1]}|${id[2]}|phone".toByteArray())      // identity goes first on every new link
        c.start()
        return c
    }

    fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) if (a is java.net.Inet4Address && a.isSiteLocalAddress) return a.hostAddress ?: "?"
            }
        } catch (_: Exception) {}
        return "?"
    }

    private fun beaconTx() {
        val sock = try { DatagramSocket().apply { broadcast = true } } catch (_: Exception) { return }
        while (alive) {
            try {
                val id = identity()
                val msg = "SPL1|${id[0]}|${id[1]}|${id[2]}|$port|phone".toByteArray()
                val targets = HashSet<String>().apply { add("255.255.255.255") }
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) ia.broadcast?.hostAddress?.let { targets.add(it) }
                }
                for (t in targets) try { sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), 47878)) } catch (_: Exception) {}
                Thread.sleep(2000)
            } catch (_: InterruptedException) { break } catch (_: Exception) {}
        }
        sock.close()
    }

    private fun beaconRx() {
        val sock = try {
            DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(47878)); soTimeout = 1000 }
        } catch (_: Exception) { return }
        val buf = ByteArray(512)
        while (alive) {
            try {
                val pk = DatagramPacket(buf, buf.size)
                sock.receive(pk)
                val p = String(pk.data, 0, pk.length).split("|")
                if (p.size >= 6 && p[0] == "SPL1") listener.onBeacon(p[1], p[2], p[3], pk.address.hostAddress ?: continue, p[4].toInt(), p[5])
            } catch (_: java.net.SocketTimeoutException) {} catch (_: Exception) { if (!alive) break }
        }
        sock.close()
    }
}
