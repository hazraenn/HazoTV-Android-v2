package com.hazotv.app

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    data class Channel(var num: Int, val name: String, val freq: Int, val pol: String, val sr: Int, val sid: Int, val tag: String)

    private val channels = mutableListOf(
        Channel(1, "TRT 1 HD", 11958, "V", 27500, 10501, "FHD"),
        Channel(2, "TRT 4K", 10980, "V", 12500, 16301, "4K"),
        Channel(3, "ATV HD", 12053, "H", 27500, 10300, "FHD"),
        Channel(4, "STAR TV HD", 12015, "H", 27500, 10800, "FHD"),
        Channel(5, "SHOW TV HD", 12219, "H", 6500, 11000, "FHD"),
        Channel(6, "BEYAZ TV HD", 12380, "V", 27500, 51200, "FHD"),
        Channel(7, "KANAL D HD", 11977, "H", 27500, 1150, "FHD"),
        Channel(8, "TV8 HD", 12356, "H", 7100, 14300, "FHD"),
        Channel(9, "NOW HD", 12336, "H", 5520, 7700, "FHD"),
        Channel(10, "TRT HABER HD", 11958, "V", 27500, 10503, "FHD")
    )

    private var currentIdx = 0
    private var lnbLow = 9750
    private var lnbHigh = 10600
    private var diseqcPort = 0

    private lateinit var driver: KankyUsbDriver
    private lateinit var usbManager: UsbManager
    private var player: ExoPlayer? = null
    private lateinit var infoBanner: LinearLayout
    private lateinit var chListPanel: LinearLayout
    private lateinit var bottomDock: LinearLayout
    private lateinit var tvChNum: TextView
    private lateinit var tvChName: TextView
    private lateinit var tvTpInfo: TextView
    private lateinit var tvSignal: TextView
    private lateinit var tvUsbStatus: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var adapter: ChannelAdapter
    private lateinit var gestureDetector: GestureDetector
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideBannerRun = Runnable { infoBanner.visibility = View.GONE }
    private val hideDockRun = Runnable { if (driver.connected) bottomDock.visibility = View.GONE }

    private val ACTION_USB_PERM = "com.hazotv.app.USB_PERMISSION"
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERM -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    @Suppress("DEPRECATION")
                    val rawDev: UsbDevice? = if (Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    val dev: UsbDevice? = rawDev ?: driver.findDevice(usbManager)
                    if (granted && dev != null) {
                        connectUsb(dev)
                    } else if (!granted) {
                        tvUsbStatus.text = "● USB İzni Reddedildi"
                        tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    tryConnectUsb()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    driver.close()
                    tvUsbStatus.text = "● USB OTG Çıkarıldı"
                    tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
                    showDockBriefly()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        infoBanner = findViewById(R.id.infoBanner)
        chListPanel = findViewById(R.id.chListPanel)
        bottomDock = findViewById(R.id.bottomDock)
        tvChNum = findViewById(R.id.tvChNum)
        tvChName = findViewById(R.id.tvChName)
        tvTpInfo = findViewById(R.id.tvTpInfo)
        tvSignal = findViewById(R.id.tvSignal)
        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        rvChannels = findViewById(R.id.rvChannels)

        loadMemory()

        for (bid in intArrayOf(
            R.id.btnCloseList, R.id.btnListUp, R.id.btnListDown, R.id.btnListMenu,
            R.id.btnDockPrev, R.id.btnDockNext, R.id.btnDockList, R.id.btnDockInfo, R.id.btnDockMenu,
            R.id.btnAlwaysMenu
        )) {
            findViewById<Button>(bid).apply {
                background = makeGlassSelector()
                setOnFocusChangeListener { _, hasFocus ->
                    setTextColor(if (hasFocus) Color.WHITE else Color.parseColor("#0F172A"))
                }
            }
        }
        findViewById<Button>(R.id.btnCloseList).setOnClickListener { closeChList() }
        findViewById<Button>(R.id.btnListUp).setOnClickListener { moveSelectedChannel(-1) }
        findViewById<Button>(R.id.btnListDown).setOnClickListener { moveSelectedChannel(1) }
        findViewById<Button>(R.id.btnListMenu).setOnClickListener { openSettingsMenu() }

        findViewById<Button>(R.id.btnDockPrev).setOnClickListener { stepChannel(-1) }
        findViewById<Button>(R.id.btnDockNext).setOnClickListener { stepChannel(1) }
        findViewById<Button>(R.id.btnDockList).setOnClickListener { toggleChList() }
        findViewById<Button>(R.id.btnDockInfo).setOnClickListener { toggleBanner() }
        findViewById<Button>(R.id.btnDockMenu).setOnClickListener { openSettingsMenu() }
        findViewById<Button>(R.id.btnAlwaysMenu).setOnClickListener { openSettingsMenu() }

        adapter = ChannelAdapter()
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = adapter
        infoBanner.setOnClickListener { openSettingsMenu() }

        val pv = findViewById<PlayerView>(R.id.playerView)
        player = ExoPlayer.Builder(this).build().also {
            pv.player = it
            pv.useController = false
        }
        pv.isClickable = true
        pv.setOnTouchListener { _, ev ->
            gestureDetector.onTouchEvent(ev)
            true
        }

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                showBannerBriefly()
                showDockBriefly()
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > abs(dy) && abs(dx) > 80) {
                    if (dx > 0) openChList() else closeChList()
                    return true
                } else if (abs(dy) > 80 && chListPanel.visibility != View.VISIBLE) {
                    stepChannel(if (dy < 0) 1 else -1)
                    return true
                }
                return false
            }
        })

        driver = KankyUsbDriver(this)
        usbManager = getSystemService(USB_SERVICE) as UsbManager
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERM)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, filter)

        tryConnectUsb()
        showBannerBriefly()
        showDockBriefly()
    }

    override fun onResume() {
        super.onResume()
        if (!driver.connected) tryConnectUsb()
    }

    private fun makeGlassSelector(): StateListDrawable {
        fun pill(fillHex: String, strokeHex: String, strokePx: Int): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 28f
                setColor(Color.parseColor(fillHex))
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill("#CC0F172A", "#FFFFFFFF", 3))
            addState(intArrayOf(android.R.attr.state_focused), pill("#BB1E293B", "#FFFFFFFF", 4))
            addState(intArrayOf(), pill("#80F8FAFC", "#B0FFFFFF", 2))
        }
    }

    private fun tryConnectUsb() {
        val dev = driver.findDevice(usbManager)
        if (dev == null) {
            tvUsbStatus.text = "● USB OTG Bekleniyor"
            tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
            bottomDock.visibility = View.VISIBLE
            return
        }
        if (usbManager.hasPermission(dev)) {
            connectUsb(dev)
        } else {
            val permIntent = Intent(ACTION_USB_PERM).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(dev, PendingIntent.getBroadcast(this, 0, permIntent, flags))
        }
    }

    private fun connectUsb(dev: UsbDevice) {
        tvUsbStatus.text = "● USB Başlatılıyor..."
        tvUsbStatus.setTextColor(Color.parseColor("#D97706"))
        Thread {
            val ok = driver.open(usbManager, dev)
            uiHandler.post {
                if (ok) {
                    tvUsbStatus.text = "● Bağlandı (Kanky 4K)"
                    tvUsbStatus.setTextColor(Color.parseColor("#059669"))
                    driver.startUdpStream(12345)
                    tuneChannel(currentIdx)
                    showDockBriefly()
                } else {
                    tvUsbStatus.text = "● Hata: ${driver.lastError}"
                    tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
                    bottomDock.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun loadMemory() {
        val prefs = getSharedPreferences("hazo_prefs", MODE_PRIVATE)
        lnbLow = prefs.getInt("lnb_low", 9750)
        lnbHigh = prefs.getInt("lnb_high", 10600)
        diseqcPort = prefs.getInt("diseqc", 0)
        val savedJson = prefs.getString("channels_json", null)
        if (!savedJson.isNullOrEmpty()) {
            try {
                val arr = JSONArray(savedJson)
                if (arr.length() > 0) {
                    channels.clear()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        channels.add(Channel(o.getInt("num"), o.getString("name"), o.getInt("freq"), o.getString("pol"), o.getInt("sr"), o.getInt("sid"), o.optString("tag", "HD")))
                    }
                }
            } catch (_: Exception) {}
        }
        currentIdx = prefs.getInt("last_idx", 0).coerceIn(0, (channels.size - 1).coerceAtLeast(0))
    }

    private fun saveMemory() {
        val arr = JSONArray()
        channels.forEach { c ->
            arr.put(JSONObject().apply {
                put("num", c.num); put("name", c.name); put("freq", c.freq)
                put("pol", c.pol); put("sr", c.sr); put("sid", c.sid); put("tag", c.tag)
            })
        }
        getSharedPreferences("hazo_prefs", MODE_PRIVATE).edit()
            .putInt("last_idx", currentIdx)
            .putInt("lnb_low", lnbLow)
            .putInt("lnb_high", lnbHigh)
            .putInt("diseqc", diseqcPort)
            .putString("channels_json", arr.toString())
            .apply()
    }

    private fun moveSelectedChannel(delta: Int) {
        val target = (currentIdx + delta).coerceIn(0, channels.size - 1)
        if (target == currentIdx) return
        val ch = channels.removeAt(currentIdx)
        channels.add(target, ch)
        channels.forEachIndexed { idx, item -> item.num = idx + 1 }
        currentIdx = target
        saveMemory()
        adapter.notifyDataSetChanged()
        tvChNum.text = "%04d".format(ch.num)
    }

    private fun openSettingsMenu() {
        val items = arrayOf(
            "🔌 USB OTG Yeniden Bağlan",
            "🛰️ Anten & DiSEqC Ayarları ($lnbLow / $lnbHigh)",
            "📋 Seçili Kanalı 1. Sıraya Taşı",
            "🔧 USB OTG Tanılama (Ayrıntılı)"
        )
        AlertDialog.Builder(this)
            .setTitle("Hazo TV — Ayarlar & Menü")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> tryConnectUsb()
                    1 -> showAntennaDialog()
                    2 -> {
                        if (currentIdx > 0) {
                            val ch = channels.removeAt(currentIdx)
                            channels.add(0, ch)
                            channels.forEachIndexed { i, c -> c.num = i + 1 }
                            currentIdx = 0
                            saveMemory()
                            adapter.notifyDataSetChanged()
                            Toast.makeText(this, "${ch.name} 1. sıraya taşındı", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> AlertDialog.Builder(this)
                        .setTitle("USB OTG Tanılama")
                        .setMessage(driver.getDiagnostics(usbManager))
                        .setPositiveButton("Yeniden Dene") { _, _ -> tryConnectUsb() }
                        .setNegativeButton("Kapat", null)
                        .show()
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showAntennaDialog() {
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 10) }
        val etLow = EditText(this).apply { hint = "LNB Alt (9750)"; setText(lnbLow.toString()) }
        val etHigh = EditText(this).apply { hint = "LNB Üst (10600)"; setText(lnbHigh.toString()) }
        val etDis = EditText(this).apply { hint = "DiSEqC (0-4)"; setText(diseqcPort.toString()) }
        lay.addView(etLow); lay.addView(etHigh); lay.addView(etDis)
        AlertDialog.Builder(this)
            .setTitle("Anten & DiSEqC")
            .setView(lay)
            .setPositiveButton("Kaydet") { _, _ ->
                lnbLow = etLow.text.toString().toIntOrNull() ?: 9750
                lnbHigh = etHigh.text.toString().toIntOrNull() ?: 10600
                diseqcPort = (etDis.text.toString().toIntOrNull() ?: 0).coerceIn(0, 4)
                saveMemory()
                Toast.makeText(this, "Anten ayarları kaydedildi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    private fun isDockFocused(): Boolean {
        val f = currentFocus ?: return false
        return f.id in setOf(R.id.btnDockPrev, R.id.btnDockNext, R.id.btnDockList, R.id.btnDockInfo, R.id.btnDockMenu, R.id.btnAlwaysMenu)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val listOpen = chListPanel.visibility == View.VISIBLE
        val dockFocused = isDockFocused()
        showDockBriefly()
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { stepChannel(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { stepChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (!listOpen && !dockFocused) { stepChannel(1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (!listOpen && !dockFocused) { stepChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!listOpen && !dockFocused) { openChList(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (listOpen) { closeChList(); return true }
                if (!dockFocused) { showBannerBriefly(); return true }
            }
            KeyEvent.KEYCODE_BACK -> {
                if (listOpen) { closeChList(); return true }
                if (dockFocused) { findViewById<PlayerView>(R.id.playerView).requestFocus(); return true }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!listOpen && !dockFocused) { toggleBanner(); showDockBriefly(); return true }
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> { openSettingsMenu(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun stepChannel(delta: Int) {
        val next = (currentIdx + delta + channels.size) % channels.size
        tuneChannel(next)
    }

    private fun tuneChannel(idx: Int) {
        currentIdx = idx
        saveMemory()
        val ch = channels[idx]
        tvChNum.text = "%04d".format(ch.num)
        tvChName.text = "${ch.name}  [${ch.tag}]"
        tvTpInfo.text = "Türksat 4A/5B/6A 42.0°E • ${ch.freq} MHz ${ch.pol} • SR ${ch.sr}"
        if (chListPanel.visibility != View.VISIBLE) showBannerBriefly()

        if (driver.connected) {
            Thread {
                val st = driver.tuneTransponder(ch.freq, ch.pol, ch.sr, lnbLow, lnbHigh, diseqcPort)
                uiHandler.post {
                    tvSignal.text = "Sinyal %${st.strengthPct} • Kalite %${st.qualityPct}"
                    player?.apply {
                        setMediaItem(MediaItem.fromUri("udp://@127.0.0.1:12345"))
                        prepare()
                        playWhenReady = true
                    }
                }
            }.start()
        }
    }

    private fun openChList() {
        infoBanner.visibility = View.GONE
        chListPanel.visibility = View.VISIBLE
        rvChannels.requestFocus()
    }
    private fun closeChList() { chListPanel.visibility = View.GONE }
    private fun toggleChList() { if (chListPanel.visibility == View.VISIBLE) closeChList() else openChList() }
    private fun toggleBanner() { if (infoBanner.visibility == View.VISIBLE) infoBanner.visibility = View.GONE else showBannerBriefly() }
    private fun showBannerBriefly() {
        if (chListPanel.visibility == View.VISIBLE) return
        infoBanner.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideBannerRun)
        uiHandler.postDelayed(hideBannerRun, 5000)
    }
    private fun showDockBriefly() {
        bottomDock.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideDockRun)
        if (driver.connected) uiHandler.postDelayed(hideDockRun, 5000)
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        player?.release()
        driver.close()
    }

    inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.VH>() {
        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                setPadding(24, 20, 24, 20)
                textSize = 14f
                setTextColor(Color.parseColor("#0F172A"))
                background = makeGlassSelector()
                isFocusable = true
                isClickable = true
                setOnFocusChangeListener { _, hasFocus ->
                    setTextColor(if (hasFocus) Color.WHITE else Color.parseColor("#0F172A"))
                }
            }
            return VH(tv)
        }
        override fun getItemCount() = channels.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = channels[position]
            holder.tv.text = "%04d   %s   [%s]".format(ch.num, ch.name, ch.tag)
            holder.tv.setOnClickListener { tuneChannel(position); closeChList() }
        }
    }
}
