package com.example.stopwatchsync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

object Proto {
    // Same UUID is used by the Windows app. Do not change one without the other.
    val UUID: java.util.UUID = java.util.UUID.fromString("8a3c1f52-5e7b-4d0a-9c11-2b6f0d4e7a90")
    const val TOLERANCE = 0.005   // seconds: below this the two-decimal readouts match
    const val SAMPLES = 10        // ping samples per measurement
}

/** The in-app stopwatch. Value = accumulated adjustments + monotonic time since start. */
class Clock {
    private var running = false
    private var startNs = 0L
    private var base = 0.0
    @Synchronized fun now(): Double =
        if (running) base + (System.nanoTime() - startNs) / 1e9 else base
    @Synchronized fun start() { if (!running) { startNs = System.nanoTime(); running = true } }
    @Synchronized fun reset() { running = false; base = 0.0 }
    @Synchronized fun adjust(d: Double) { base += d }
}

class Peer(val socket: BluetoothSocket, val name: String) {
    private val out = socket.outputStream.bufferedWriter(Charsets.UTF_8)
    val pongs = LinkedBlockingQueue<DoubleArray>()
    @Volatile var alive = true
    fun send(line: String) = synchronized(out) { out.write(line); out.write("\n"); out.flush() }
}

/**
 * Protocol (text lines over RFCOMM, any side can be the controller):
 *   START            -> reset + start stopwatch
 *   PING id t0       -> reply PONG id t0 tf   (tf = my stopwatch right now)
 *   ADJUST delta     -> stopwatch += delta (seconds, signed)
 *   RESET            -> stop + zero stopwatch
 */
@SuppressLint("MissingPermission")
class SyncEngine(private val logger: (String) -> Unit) {
    val clock = Clock()
    val peers = CopyOnWriteArrayList<Peer>()
    @Volatile var syncing = false
    private var seq = 0

    fun log(m: String) = logger(m)
    private fun f(x: Double) = String.format(Locale.US, "%.6f", x)

    fun addPeer(s: BluetoothSocket) {
        val name = try { s.remoteDevice.name ?: s.remoteDevice.address } catch (e: Exception) { "device" }
        val p = Peer(s, name)
        peers.add(p)
        log("Connected: $name (${peers.size} device(s) connected)")
        thread(name = "read-$name") {
            try {
                val r = s.inputStream.bufferedReader(Charsets.UTF_8)
                while (true) {
                    val line = r.readLine() ?: break
                    onLine(p, line)
                }
            } catch (_: IOException) {}
            p.alive = false
            peers.remove(p)
            log("Disconnected: $name")
        }
    }

    private fun onLine(p: Peer, line: String) {
        val t = clock.now() // read the stopwatch the instant the line arrives
        val a = line.trim().split(" ")
        try {
            when (a[0]) {
                "PING" -> p.send("PONG ${a[1]} ${a[2]} ${f(t)}")
                "PONG" -> p.pongs.offer(doubleArrayOf(a[1].toDouble(), a[2].toDouble(), a[3].toDouble(), t))
                "START" -> { clock.reset(); clock.start(); log("START command from ${p.name}: my stopwatch started") }
                "ADJUST" -> {
                    val d = a[1].toDouble(); clock.adjust(d)
                    log("${p.name} told me to adjust by ${String.format(Locale.US, "%+.1f", d * 1000)} ms")
                }
                "RESET" -> { clock.reset(); log("RESET command from ${p.name}") }
            }
        } catch (e: Exception) { log("Bad message '$line': ${e.message}") }
    }

    fun resetAll() {
        syncing = false
        clock.reset()
        peers.forEach { try { it.send("RESET") } catch (_: IOException) {} }
        log("Reset sent to all devices")
    }

    fun stopSync() { if (syncing) { syncing = false; log("Synchronization stopped by user") } }

    /** Returns (offset, rtt) in seconds. offset = peer stopwatch - my stopwatch. */
    private fun measure(p: Peer): Pair<Double, Double>? {
        var bestRtt = Double.MAX_VALUE
        var bestOff = 0.0
        var got = 0
        p.pongs.clear()
        repeat(Proto.SAMPLES) {
            val id = ++seq
            val t0 = clock.now()
            try { p.send("PING $id ${f(t0)}") } catch (e: IOException) { return null }
            val deadline = System.nanoTime() + 1_000_000_000L
            while (true) {
                val remain = deadline - System.nanoTime()
                if (remain <= 0) break
                val r = p.pongs.poll(remain, TimeUnit.NANOSECONDS) ?: break
                if (r[0].toInt() != id) continue
                val rtt = r[3] - t0
                val off = r[2] - (t0 + rtt / 2.0) // assume the trip there takes half the round trip
                got++
                if (rtt < bestRtt) { bestRtt = rtt; bestOff = off }
                break
            }
        }
        return if (got == 0) null else Pair(bestOff, bestRtt)
    }

    fun startSync() {
        if (syncing) { log("Already running"); return }
        val targets = peers.filter { it.alive }
        if (targets.isEmpty()) { log("No connected devices. Connect first."); return }
        syncing = true
        clock.reset(); clock.start()
        targets.forEach { try { it.send("START") } catch (_: IOException) {} }
        log("START sent to ${targets.size} device(s); my stopwatch started (I am the reference clock)")
        thread(name = "sync-loop") {
            var wasSynced = false
            var round = 0
            while (syncing) {
                round++
                val ps = peers.filter { it.alive }
                var allOk = ps.isNotEmpty()
                var worst = 0.0
                log("--- round $round: measuring ${ps.size} device(s) ---")
                for (p in ps) {
                    val m = measure(p)
                    if (m == null) { log("${p.name}: no reply (timeout)"); allOk = false; continue }
                    val (off, rtt) = m
                    worst = max(worst, abs(off))
                    val line = "${p.name}: offset ${String.format(Locale.US, "%+.1f", off * 1000)} ms, " +
                        "round trip ${String.format(Locale.US, "%.1f", rtt * 1000)} ms " +
                        "(est. one-way delay ${String.format(Locale.US, "%.1f", rtt * 500)} ms)"
                    if (abs(off) >= Proto.TOLERANCE) {
                        allOk = false
                        log("$line -> instructing ADJUST ${String.format(Locale.US, "%+.1f", -off * 1000)} ms")
                        try { p.send("ADJUST ${f(-off)}") } catch (_: IOException) {}
                    } else log("$line -> OK")
                }
                if (allOk) {
                    log("SYNCHRONIZED: all ${ps.size} device(s) match to 2 dp (worst difference ${String.format(Locale.US, "%.1f", worst * 1000)} ms). Still checking...")
                } else if (wasSynced) log("Sync was lost, resynchronizing...")
                wasSynced = allOk
                try { Thread.sleep(if (allOk) 1000 else 300) } catch (_: InterruptedException) {}
            }
        }
    }
}
