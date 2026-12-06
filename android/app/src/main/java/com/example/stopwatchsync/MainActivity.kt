package com.example.stopwatchsync

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.*
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {
    private lateinit var engine: SyncEngine
    private lateinit var timerView: TextView
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private var adapter: BluetoothAdapter? = null
    private val ui = Handler(Looper.getMainLooper())
    private var listening = false
    private val sb = StringBuilder()
    private val tf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        engine = SyncEngine { m -> appendLog(m) }
        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 48, 24, 24) }
        timerView = TextView(this).apply {
            text = "0.00"; textSize = 56f; typeface = Typeface.MONOSPACE; gravity = Gravity.CENTER
        }
        root.addView(timerView)
        fun btn(t: String, a: () -> Unit) = Button(this).apply {
            text = t; setOnClickListener { a() }
        }
        val row1 = LinearLayout(this); val row2 = LinearLayout(this)
        listOf(btn("Connect") { pickDevice() }, btn("Start sync") { engine.startSync() })
            .forEach { row1.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        listOf(btn("Stop sync") { engine.stopSync() }, btn("Reset all") { engine.resetAll() })
            .forEach { row2.addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        root.addView(row1); root.addView(row2)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
        scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        ui.post(object : Runnable {
            override fun run() {
                timerView.text = String.format(Locale.US, "%.2f", engine.clock.now())
                ui.postDelayed(this, 10)
            }
        })

        if (adapter == null) { appendLog("This device has no Bluetooth."); return }
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), 1)
        } else startListening()
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) startListening()
        else appendLog("Bluetooth permission denied; the app cannot work without it.")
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

    private fun startListening() {
        val ad = adapter ?: return
        if (!ad.isEnabled) appendLog("Bluetooth is off. Turn it on, then reopen the app.")
        if (listening) return
        listening = true
        thread(name = "accept") {
            try {
                val ss = ad.listenUsingRfcommWithServiceRecord("StopwatchSync", Proto.UUID)
                appendLog("Listening for incoming connections (pair devices in system Bluetooth settings first)")
                while (true) engine.addPeer(ss.accept())
            } catch (e: IOException) { appendLog("Listener stopped: ${e.message}"); listening = false }
        }
    }

    private fun pickDevice() {
        val ad = adapter ?: return
        val devs: List<BluetoothDevice> = ad.bondedDevices.toList()
        if (devs.isEmpty()) { appendLog("No paired devices. Pair in system Bluetooth settings first."); return }
        AlertDialog.Builder(this).setTitle("Connect to paired device")
            .setItems(devs.map { "${it.name} (${it.address})" }.toTypedArray()) { _, i -> connect(devs[i]) }
            .show()
    }

    private fun connect(d: BluetoothDevice) {
        appendLog("Connecting to ${d.name}...")
        thread(name = "connect") {
            try {
                adapter?.cancelDiscovery()
                val s = d.createRfcommSocketToServiceRecord(Proto.UUID)
                s.connect()
                engine.addPeer(s)
            } catch (e: IOException) {
                appendLog("Connect failed: ${e.message} (is the app open and listening on that device?)")
            }
        }
    }
}
