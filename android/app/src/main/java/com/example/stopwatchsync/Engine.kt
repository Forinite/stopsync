package com.example.stopwatchsync

import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max

const val TOLERANCE = 0.005   // seconds: below this the 2-decimal readouts match
const val SAMPLES = 10        // ping samples per measurement

/** The in-app stopwatch: accumulated adjustments + monotonic time since start. */
class Clock {
    private var running = false
    private var startNs = 0L
    private var base = 0.0
    @Synchronized fun now(): Double = if (running) base + (System.nanoTime() - startNs) / 1e9 else base
    @Synchronized fun start() { if (!running) { startNs = System.nanoTime(); running = true } }
    @Synchronized fun reset() { running = false; base = 0.0 }
    @Synchronized fun adjust(d: Double) { base += d }
}

/** One linked device. [sender] hides the transport (Nearby or TCP). */
class Peer(val key: String, var name: String, private val sender: (String) -> Unit) {
    val pongs = LinkedBlockingQueue<DoubleArray>()
    @Volatile var alive = true
    fun send(line: String) = sender(line)
}

/**
 * Text-line protocol, identical on phone and PC; any device can be the controller:
 *   HELLO id name   START   PING id t0 -> PONG id t0 tf   ADJUST delta   RESET
 */
class SyncEngine(private val logger: (String) -> Unit) {
    val clock = Clock()
    val peers = CopyOnWriteArrayList<Peer>()
    @Volatile var syncing = false
    var onPeersChanged: () -> Unit = {}
    private var seq = 0

    fun log(m: String) = logger(m)
    private fun f(x: Double) = String.format(Locale.US, "%.6f", x)
    private fun ms(x: Double, fmt: String = "%+.1f") = String.format(Locale.US, fmt, x * 1000)

    fun addPeer(p: Peer) { peers.add(p); onPeersChanged() }
    fun removePeer(p: Peer) {
        p.alive = false
        if (peers.remove(p)) { log("Disconnected: ${p.name}"); onPeersChanged() }
    }

    fun onLine(p: Peer, line: String) {
        val t = clock.now() // read the stopwatch the instant the message arrives
        val a = line.trim().split(" ")
        try {
            when (a[0]) {
                "HELLO" -> { p.name = a.drop(2).joinToString(" "); log("Connected: ${p.name}"); onPeersChanged() }
                "PING" -> p.send("PONG ${a[1]} ${a[2]} ${f(t)}")
                "PONG" -> p.pongs.offer(doubleArrayOf(a[1].toDouble(), a[2].toDouble(), a[3].toDouble(), t))
                "START" -> { clock.reset(); clock.start(); log("START command from ${p.name}: my stopwatch started") }
                "ADJUST" -> { val d = a[1].toDouble(); clock.adjust(d); log("${p.name} told me to adjust by ${ms(d)} ms") }
                "RESET" -> { clock.reset(); log("RESET command from ${p.name}") }
            }
        } catch (e: Exception) { log("Bad message '$line': ${e.message}") }
    }

    fun resetAll() {
        syncing = false
        clock.reset()
        peers.forEach { it.send("RESET") }
        log("Reset sent to all devices")
    }

    fun stopSync() { if (syncing) { syncing = false; log("Synchronization stopped by user") } }

    /** (offset, rtt) in seconds; offset = peer stopwatch - my stopwatch. Uses the lowest-RTT sample. */
    private fun measure(p: Peer): Pair<Double, Double>? {
        var bestRtt = Double.MAX_VALUE; var bestOff = 0.0; var got = 0
        p.pongs.clear()
        repeat(SAMPLES) {
            val id = ++seq
            val t0 = clock.now()
            p.send("PING $id ${f(t0)}")
            val deadline = System.nanoTime() + 1_000_000_000L
            while (true) {
                val remain = deadline - System.nanoTime()
                if (remain <= 0) break
                val r = p.pongs.poll(remain, TimeUnit.NANOSECONDS) ?: break
                if (r[0].toInt() != id) continue
                val rtt = r[3] - t0
                val off = r[2] - (t0 + rtt / 2.0) // the trip there is assumed to be half the round trip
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
        if (targets.isEmpty()) { log("No connected devices yet. Wait for them to appear."); return }
        syncing = true
        clock.reset(); clock.start()
        targets.forEach { it.send("START") }
        log("START sent to ${targets.size} device(s); my stopwatch started (I am the reference clock)")
        thread(name = "sync-loop") {
            var was = false; var round = 0
            while (syncing) {
                round++
                val ps = peers.filter { it.alive }
                var allOk = ps.isNotEmpty(); var worst = 0.0
                log("--- round $round: measuring ${ps.size} device(s) ---")
                for (p in ps) {
                    val m = measure(p)
                    if (m == null) { log("${p.name}: no reply (timeout)"); allOk = false; continue }
                    val (off, rtt) = m
                    worst = max(worst, abs(off))
                    val line = "${p.name}: offset ${ms(off)} ms, round trip ${ms(rtt, "%.1f")} ms (est. one-way delay ${ms(rtt / 2, "%.1f")} ms)"
                    if (abs(off) >= TOLERANCE) {
                        allOk = false
                        log("$line -> instructing ADJUST ${ms(-off)} ms")
                        p.send("ADJUST ${f(-off)}")
                    } else log("$line -> OK")
                }
                if (allOk) log("SYNCHRONIZED: all ${ps.size} device(s) match to 2 dp (worst difference ${ms(worst, "%.1f")} ms). Still checking...")
                else if (was) log("Sync was lost, resynchronizing...")
                was = allOk
                try { Thread.sleep(if (allOk) 1000 else 300) } catch (_: InterruptedException) {}
            }
        }
    }
}
