package com.example.stopwatchsync

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Link to PCs over the local network (same Wi-Fi or a phone hotspot, no internet needed).
 * The phone shouts a UDP beacon every 2 s and accepts TCP connections; the PC finds the beacon and connects.
 * Messages are text lines.
 */
class LanLink(private val id: String, private val name: String, private val engine: SyncEngine) {
    @Volatile private var alive = false
    private var srv: ServerSocket? = null
    var port = 0
        private set

    fun start() {
        if (alive) return
        alive = true
        val s = ServerSocket(0)
        srv = s; port = s.localPort
        thread(name = "lan-accept") {
            while (alive) { try { handle(s.accept()) } catch (_: Exception) { break } }
        }
        thread(name = "lan-beacon") { beacon() }
    }

    private fun handle(sock: Socket) {
        try { sock.tcpNoDelay = true } catch (_: Exception) {}
        val out = sock.getOutputStream()
        val lock = Any()
        val peer = Peer("lan-${sock.inetAddress.hostAddress}", "PC") { line ->
            try { synchronized(lock) { out.write((line + "\n").toByteArray()); out.flush() } } catch (_: Exception) {}
        }
        engine.addPeer(peer)
        peer.send("HELLO $id $name")
        thread(name = "lan-read") {
            try {
                val r = sock.getInputStream().bufferedReader()
                while (true) { val l = r.readLine() ?: break; engine.onLine(peer, l) }
            } catch (_: Exception) {}
            try { sock.close() } catch (_: Exception) {}
            engine.removePeer(peer)
        }
    }

    fun localIp(): String {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in ni.inetAddresses) if (a is java.net.Inet4Address && a.isSiteLocalAddress) return a.hostAddress ?: "?"
            }
        } catch (_: Exception) {}
        return "none"
    }

    private fun beacon() {
        val sock = try { DatagramSocket().apply { broadcast = true } } catch (_: Exception) { return }
        val msg = "SSY1|$id|${name.replace('|', ' ')}|$port|phone".toByteArray()
        while (alive) {
            try {
                val targets = HashSet<String>().apply { add("255.255.255.255") }
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) ia.broadcast?.hostAddress?.let { targets.add(it) }
                }
                for (t in targets) try { sock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), 47879)) } catch (_: Exception) {}
                Thread.sleep(2000)
            } catch (_: InterruptedException) { break } catch (_: Exception) {}
        }
        sock.close()
    }
}
