package com.example.stopwatchsync

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.*
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private lateinit var engine: SyncEngine
    private lateinit var lan: LanLink
    private lateinit var client: ConnectionsClient
    private lateinit var timerView: TextView
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var btOnly: CheckBox
    private val ui = Handler(Looper.getMainLooper())
    private val sb = StringBuilder()
    private val tf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val myId = UUID.randomUUID().toString().take(8)
    private val myName = (Build.MODEL ?: "phone").replace('|', ' ')
    private val service = "com.example.stopwatchsync"
    private val found = HashMap<String, String>()          // endpointId -> "id|name"
    private val names = HashMap<String, String>()
    private val nbPeers = HashMap<String, Peer>()
    private var started = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = SyncEngine { m -> appendLog(m) }
        engine.onPeersChanged = { runOnUiThread { statusView.text = "Devices connected: ${engine.peers.size}   |   LAN ${lan.localIp()}:${lan.port}" } }
        lan = LanLink(myId, myName, engine)
        client = Nearby.getConnectionsClient(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24) }
        timerView = TextView(this).apply { text = "0.00"; textSize = 56f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER }
        statusView = TextView(this).apply { text = "Starting..."; gravity = Gravity.CENTER; textSize = 12f }
        root.addView(timerView); root.addView(statusView)
        fun btn(t: String, a: () -> Unit) = Button(this).apply { text = t; setOnClickListener { a() } }
        val row = LinearLayout(this)
        listOf(btn("Start sync") { engine.startSync() }, btn("Stop sync") { engine.stopSync() }, btn("Reset all") { engine.resetAll() })
            .forEach { row.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        root.addView(row)
        btOnly = CheckBox(this).apply {
            text = "Bluetooth-only search between phones"; isChecked = true
            setOnCheckedChangeListener { _, _ -> if (started) startNearby() }
        }
        root.addView(btOnly)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
        scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        ui.post(object : Runnable {
            override fun run() { timerView.text = String.format(Locale.US, "%.2f", engine.clock.now()); ui.postDelayed(this, 10) }
        })

        val need = perms().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) startNetworking() else requestPermissions(need.toTypedArray(), 1)
    }

    private fun perms(): List<String> {
        val l = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) l += listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        if (Build.VERSION.SDK_INT >= 33) l += Manifest.permission.NEARBY_WIFI_DEVICES
        return l
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) startNetworking()
        else appendLog("Permissions denied. Nearby search cannot work without them (also switch Bluetooth and Location on).")
    }

    private fun appendLog(m: String) {
        val line = "[${tf.format(Date())}] $m\n"
        runOnUiThread {
            sb.append(line)
            if (sb.length > 30000) sb.delete(0, sb.length - 20000)
            logView.text = sb
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun startNetworking() {
        started = true
        try { lan.start(); appendLog("PC link ready on ${lan.localIp()}:${lan.port} (PCs on the same Wi-Fi/hotspot find this phone automatically)") }
        catch (e: Exception) { appendLog("PC link failed: ${e.message}") }
        startNearby()
    }

    private fun advName() = "$myId|$myName"

    private fun startNearby() {
        try { client.stopAdvertising(); client.stopDiscovery(); client.stopAllEndpoints() } catch (_: Exception) {}
        found.clear(); nbPeers.values.forEach { engine.removePeer(it) }; nbPeers.clear()
        val low = btOnly.isChecked
        client.startAdvertising(advName(), service, connCb,
            AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).setLowPower(low).build())
            .addOnSuccessListener { appendLog("Advertising to nearby phones (${if (low) "Bluetooth only" else "Bluetooth + Wi-Fi"})") }
            .addOnFailureListener { appendLog("Advertising failed: ${it.message}") }
        client.startDiscovery(service, discCb,
            DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).setLowPower(low).build())
            .addOnSuccessListener { appendLog("Searching for nearby phones...") }
            .addOnFailureListener { appendLog("Search failed: ${it.message} (are Bluetooth and Location on?)") }
    }

    // Only the phone with the smaller id asks, so two phones never both ask each other.
    private fun maybeRequest(ep: String) {
        val n = found[ep] ?: return
        if (nbPeers.containsKey(ep)) return
        if (myId < n.substringBefore('|')) {
            appendLog("Found ${n.substringAfter('|')}, connecting...")
            client.requestConnection(advName(), ep, connCb).addOnFailureListener { appendLog("Request failed: ${it.message}"); retry(ep) }
        }
    }
    private fun retry(ep: String) { ui.postDelayed({ if (found.containsKey(ep) && !nbPeers.containsKey(ep)) maybeRequest(ep) }, 4000) }

    private val discCb = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(ep: String, info: DiscoveredEndpointInfo) { found[ep] = info.endpointName; maybeRequest(ep) }
        override fun onEndpointLost(ep: String) { found.remove(ep) }
    }

    private val connCb = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(ep: String, info: ConnectionInfo) {
            names[ep] = info.endpointName.substringAfter('|')
            client.acceptConnection(ep, payloadCb)
        }
        override fun onConnectionResult(ep: String, r: ConnectionResolution) {
            if (r.status.isSuccess) {
                val p = Peer("nb-$ep", names[ep] ?: ep) { line -> client.sendPayload(ep, Payload.fromBytes(line.toByteArray())) }
                nbPeers[ep] = p
                engine.addPeer(p)
                p.send("HELLO $myId $myName")
            } else { appendLog("Link to ${names[ep]} failed (code ${r.status.statusCode})"); retry(ep) }
        }
        override fun onDisconnected(ep: String) { nbPeers.remove(ep)?.let { engine.removePeer(it) }; retry(ep) }
    }

    private val payloadCb = object : PayloadCallback() {
        override fun onPayloadReceived(ep: String, p: Payload) {
            val peer = nbPeers[ep] ?: return
            p.asBytes()?.let { engine.onLine(peer, String(it)) }
        }
        override fun onPayloadTransferUpdate(ep: String, u: PayloadTransferUpdate) {}
    }
}
