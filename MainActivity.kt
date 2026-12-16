package com.hazotv.app

import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.os.Environment
import android.util.Rational
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    data class Channel(var num: Int, val name: String, val freq: Int, val pol: String, val sr: Int, val sid: Int, val tag: String)

    private enum class DeviceKind { PHONE, TABLET, TV }

    private val defaultChannels = listOf(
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

    private val channels = mutableListOf<Channel>().apply { addAll(defaultChannels) }
    private var filterTag = "ALL"
    private var visibleChannels = mutableListOf<Channel>()

    private var currentIdx = 0
    private var lnbLow = 9750
    private var lnbHigh = 10600
    private var diseqcPort = 0
    private var pipEnabled = false
    private var activeRecFile: File? = null
    @Volatile private var tuneSeq = 0
    private var deviceKind = DeviceKind.PHONE

    private lateinit var driver: KankyUsbDriver
    private lateinit var usbManager: UsbManager
    private var player: ExoPlayer? = null
    private lateinit var infoBanner: LinearLayout
    private lateinit var chListPanel: LinearLayout
    private lateinit var channelsContainer: LinearLayout
    private lateinit var settingsContainer: LinearLayout
    private lateinit var tvPanelTitle: TextView
    private lateinit var tvChNum: TextView
    private lateinit var tvChName: TextView
    private lateinit var tvTpInfo: TextView
    private lateinit var tvEpgInfo: TextView
    private lateinit var tvStrengthLbl: TextView
    private lateinit var tvQualityLbl: TextView
    private lateinit var pbStrength: ProgressBar
    private lateinit var pbQuality: ProgressBar
    private lateinit var tvUsbStatus: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var adapter: ChannelAdapter
    private lateinit var gestureDetector: GestureDetector
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideBannerRun = Runnable { infoBanner.visibility = View.GONE }
    private val epgRefreshRun = object : Runnable {
        override fun run() {
            updateEpgUi()
            uiHandler.postDelayed(this, 3000)
        }
    }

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
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> tryConnectUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    driver.close()
                    tvUsbStatus.text = "● USB OTG Çıkarıldı"
                    tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
                    showBannerBriefly()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        hideSystemBars()

        detectDeviceKind()

        infoBanner = findViewById(R.id.infoBanner)
        chListPanel = findViewById(R.id.chListPanel)
        channelsContainer = findViewById(R.id.channelsContainer)
        settingsContainer = findViewById(R.id.settingsContainer)
        tvPanelTitle = findViewById(R.id.tvPanelTitle)
        tvChNum = findViewById(R.id.tvChNum)
        tvChName = findViewById(R.id.tvChName)
        tvTpInfo = findViewById(R.id.tvTpInfo)
        tvEpgInfo = findViewById(R.id.tvEpgInfo)
        tvStrengthLbl = findViewById(R.id.tvStrengthLbl)
        tvQualityLbl = findViewById(R.id.tvQualityLbl)
        pbStrength = findViewById(R.id.pbStrength)
        pbQuality = findViewById(R.id.pbQuality)
        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        rvChannels = findViewById(R.id.rvChannels)

        applyResponsiveLayout()
        loadMemory()
        refreshVisibleList()

        for (bid in intArrayOf(
            R.id.btnCloseList, R.id.btnFilterAll, R.id.btnFilterFhd, R.id.btnFilterHd, R.id.btnFilter4k,
            R.id.btnListUp, R.id.btnListDown, R.id.btnListJump, R.id.btnListMenu,
            R.id.btnBackToChannels, R.id.btnSetAudioSub, R.id.btnSetRec, R.id.btnSetTimeshift, R.id.btnSetPip,
            R.id.btnSetTkgs, R.id.btnSetScan, R.id.btnSetSort,
            R.id.btnSetAntenna, R.id.btnSetReset, R.id.btnSetReconnect, R.id.btnSetDiag
        )) {
            findViewById<Button>(bid).apply {
                background = makeGlassSelector()
                setOnFocusChangeListener { _, hasFocus ->
                    setTextColor(if (hasFocus) Color.WHITE else Color.parseColor("#0F172A"))
                }
            }
        }
        findViewById<Button>(R.id.btnCloseList).setOnClickListener { closeChList() }
        findViewById<Button>(R.id.btnFilterAll).setOnClickListener { setFilter("ALL") }
        findViewById<Button>(R.id.btnFilterFhd).setOnClickListener { setFilter("FHD") }
        findViewById<Button>(R.id.btnFilterHd).setOnClickListener { setFilter("HD") }
        findViewById<Button>(R.id.btnFilter4k).setOnClickListener { setFilter("4K") }

        findViewById<Button>(R.id.btnListUp).setOnClickListener { moveSelectedChannel(-1) }
        findViewById<Button>(R.id.btnListDown).setOnClickListener { moveSelectedChannel(1) }
        findViewById<Button>(R.id.btnListJump).setOnClickListener { showJumpSlotDialog(currentIdx) }
        findViewById<Button>(R.id.btnListMenu).setOnClickListener { showSettingsTab() }
        findViewById<Button>(R.id.btnBackToChannels).setOnClickListener { showChannelsTab() }
        findViewById<Button>(R.id.btnSetAudioSub).setOnClickListener { showAudioSubtitleDialog() }
        findViewById<Button>(R.id.btnSetRec).setOnClickListener { toggleRecording() }
        findViewById<Button>(R.id.btnSetTimeshift).setOnClickListener { showTimeshiftDialog() }
        findViewById<Button>(R.id.btnSetPip).apply {
            text = if (pipEnabled) "🖼 PiP Pencere: Açık" else "🖼 PiP Pencere: Kapalı"
            setOnClickListener {
                pipEnabled = !pipEnabled
                saveMemory()
                text = if (pipEnabled) "🖼 PiP Pencere: Açık" else "🖼 PiP Pencere: Kapalı"
                Toast.makeText(this@MainActivity, if (pipEnabled) "PiP açıldı" else "PiP kapatıldı", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnSetTkgs).setOnClickListener { startTkgsDialog() }
        findViewById<Button>(R.id.btnSetScan).setOnClickListener { startScanDialog() }
        findViewById<Button>(R.id.btnSetSort).setOnClickListener { openSortManagerDialog() }
        findViewById<Button>(R.id.btnSetAntenna).setOnClickListener { showAntennaDialog() }
        findViewById<Button>(R.id.btnSetReset).setOnClickListener {
            channels.clear()
            channels.addAll(defaultChannels.map { it.copy() })
            currentIdx = 0
            saveMemory()
            refreshVisibleList()
            adapter.notifyDataSetChanged()
            Toast.makeText(this, "Varsayılan liste yüklendi", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnSetReconnect).setOnClickListener {
            driver.close()
            tryConnectUsb()
        }
        findViewById<Button>(R.id.btnSetDiag).setOnClickListener {
            val devLabel = when (deviceKind) {
                DeviceKind.TV -> "Android TV"
                DeviceKind.TABLET -> "Tablet"
                DeviceKind.PHONE -> "Telefon"
            }
            AlertDialog.Builder(this)
                .setTitle("USB OTG Tanılama ($devLabel)")
                .setMessage(driver.getDiagnostics(usbManager))
                .setPositiveButton("Yeniden Dene") { _, _ -> driver.close(); tryConnectUsb() }
                .setNegativeButton("Kapat", null)
                .show()
        }

        adapter = ChannelAdapter()
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = adapter
        infoBanner.setOnClickListener { openSettingsMenu() }

        val pv = findViewById<PlayerView>(R.id.playerView)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(800, 4500, 200, 450)
            .setBackBuffer(60000, true)
            .build()
        player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build().also {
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
                if (chListPanel.visibility == View.VISIBLE) closeChList() else toggleBanner()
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
        updateBannerText(channels[currentIdx])
        showBannerBriefly()
        uiHandler.postDelayed(epgRefreshRun, 2500)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun detectDeviceKind() {
        val uiMode = getSystemService(UI_MODE_SERVICE) as UiModeManager
        if (uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            deviceKind = DeviceKind.TV
            return
        }
        val swDp = resources.configuration.smallestScreenWidthDp
        deviceKind = if (swDp >= 600) DeviceKind.TABLET else DeviceKind.PHONE
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun applyResponsiveLayout() {
        val dm = resources.displayMetrics
        val panelLp = chListPanel.layoutParams as ViewGroup.MarginLayoutParams
        val bannerLp = infoBanner.layoutParams as ViewGroup.MarginLayoutParams

        when (deviceKind) {
            DeviceKind.PHONE -> {
                val w = (dm.widthPixels * 0.29f).toInt().coerceIn(dp(185f), dp(225f))
                panelLp.width = w
                panelLp.setMargins(dp(8f), dp(6f), dp(8f), dp(6f))
                chListPanel.setPadding(dp(7f), dp(6f), dp(7f), dp(5f))
                bannerLp.setMargins(dp(14f), dp(6f), dp(14f), dp(6f))
                infoBanner.setPadding(dp(8f), dp(4f), dp(10f), dp(4f))
                tvChNum.textSize = 14.5f
                tvChNum.setPadding(0, 0, dp(8f), 0)
                tvChName.textSize = 11.5f
                tvTpInfo.textSize = 8.5f
                tvStrengthLbl.textSize = 8.5f
                tvQualityLbl.textSize = 8.5f
                tvUsbStatus.textSize = 8.5f
                for (bid in intArrayOf(
                    R.id.btnFilterAll, R.id.btnFilterFhd, R.id.btnFilterHd, R.id.btnFilter4k,
                    R.id.btnListUp, R.id.btnListDown, R.id.btnListJump, R.id.btnListMenu
                )) {
                    findViewById<Button>(bid).apply {
                        layoutParams.height = dp(23f)
                        textSize = 8.5f
                        setPadding(dp(2f), 0, dp(2f), 0)
                    }
                }
            }
            DeviceKind.TABLET -> {
                panelLp.width = dp(340f)
                panelLp.setMargins(dp(16f), dp(16f), dp(16f), dp(16f))
                bannerLp.setMargins(dp(18f), dp(16f), dp(18f), dp(16f))
                tvChNum.textSize = 26f
                tvChName.textSize = 17f
                tvTpInfo.textSize = 12f
            }
            DeviceKind.TV -> {
                panelLp.width = dp(380f)
                panelLp.setMargins(dp(24f), dp(22f), dp(24f), dp(22f))
                bannerLp.setMargins(dp(28f), dp(22f), dp(28f), dp(22f))
                tvChNum.textSize = 32f
                tvChName.textSize = 20f
                tvTpInfo.textSize = 13f
            }
        }
        chListPanel.layoutParams = panelLp
        infoBanner.layoutParams = bannerLp
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (!driver.connected && !driver.isOpening) tryConnectUsb()
    }

    private fun makeGlassSelector(): StateListDrawable {
        fun pill(fillHex: String, strokeHex: String, strokePx: Int): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f
                setColor(Color.parseColor(fillHex))
                setStroke(strokePx, Color.parseColor(strokeHex))
            }
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pill("#CC0F172A", "#FFFFFFFF", 3))
            addState(intArrayOf(android.R.attr.state_focused), pill("#BB1E293B", "#FFFFFFFF", 4))
            addState(intArrayOf(), pill("#52F8FAFC", "#99FFFFFF", 2))
        }
    }

    private fun setFilter(tag: String) {
        filterTag = tag
        refreshVisibleList()
        adapter.notifyDataSetChanged()
    }

    private fun refreshVisibleList() {
        visibleChannels = if (filterTag == "ALL") {
            channels.toMutableList()
        } else {
            channels.filter { it.tag.equals(filterTag, ignoreCase = true) }.toMutableList()
        }
    }

    private fun tryConnectUsb() {
        if (driver.connected || driver.isOpening) return
        val dev = driver.findDevice(usbManager)
        if (dev == null) {
            tvUsbStatus.text = "● USB OTG Bekleniyor"
            tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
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
        if (driver.connected || driver.isOpening) return
        tvUsbStatus.text = "● USB Başlatılıyor..."
        tvUsbStatus.setTextColor(Color.parseColor("#D97706"))
        Thread {
            val ok = driver.open(usbManager, dev)
            uiHandler.post {
                if (ok) {
                    tvUsbStatus.text = "● Bağlandı (Kanky 4K)"
                    tvUsbStatus.setTextColor(Color.parseColor("#059669"))
                    driver.startStreamServer()
                    tuneChannel(currentIdx)
                } else {
                    tvUsbStatus.text = "● Hata: ${driver.lastError}"
                    tvUsbStatus.setTextColor(Color.parseColor("#DC2626"))
                }
            }
        }.start()
    }

    private fun loadMemory() {
        val prefs = getSharedPreferences("hazo_prefs", MODE_PRIVATE)
        lnbLow = prefs.getInt("lnb_low", 9750)
        lnbHigh = prefs.getInt("lnb_high", 10600)
        diseqcPort = prefs.getInt("diseqc", 0)
        pipEnabled = prefs.getBoolean("pip_enabled", false)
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
            .putBoolean("pip_enabled", pipEnabled)
            .putString("channels_json", arr.toString())
            .apply()
    }

    private fun moveChannelTo(fromIdx: Int, toIdx: Int) {
        if (fromIdx !in channels.indices) return
        val target = toIdx.coerceIn(0, channels.size - 1)
        if (target == fromIdx) return
        val ch = channels.removeAt(fromIdx)
        channels.add(target, ch)
        channels.forEachIndexed { idx, item -> item.num = idx + 1 }
        currentIdx = target
        saveMemory()
        refreshVisibleList()
        adapter.notifyDataSetChanged()
        rvChannels.scrollToPosition(target.coerceIn(0, (visibleChannels.size - 1).coerceAtLeast(0)))
        tvChNum.text = "%04d".format(ch.num)
    }

    private fun moveSelectedChannel(delta: Int) {
        moveChannelTo(currentIdx, currentIdx + delta)
    }

    private fun showJumpSlotDialog(idx: Int) {
        if (idx !in channels.indices) return
        val ch = channels[idx]
        val et = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Yeni sıra (1 - ${channels.size})"
            setText(ch.num.toString())
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("${ch.name} — Sıra Numarası")
            .setView(et)
            .setPositiveButton("Taşı") { _, _ ->
                val target = ((et.text.toString().toIntOrNull() ?: ch.num) - 1).coerceIn(0, channels.size - 1)
                moveChannelTo(idx, target)
                Toast.makeText(this, "${ch.name} -> #${target + 1}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showSwapChannelDialog(idxA: Int) {
        if (idxA !in channels.indices) return
        val names = channels.map { "%04d  %s".format(it.num, it.name) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("${channels[idxA].name} ile Yer Değiştir")
            .setItems(names) { _, idxB ->
                if (idxA != idxB) {
                    val tmp = channels[idxA]
                    channels[idxA] = channels[idxB]
                    channels[idxB] = tmp
                    channels.forEachIndexed { i, c -> c.num = i + 1 }
                    currentIdx = idxB
                    saveMemory()
                    refreshVisibleList()
                    adapter.notifyDataSetChanged()
                    Toast.makeText(this, "Kanallar yer değiştirildi", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun openSortManagerDialog() {
        if (channels.isEmpty()) return
        val names = channels.map { "%04d  %s  [%s]".format(it.num, it.name, it.tag) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("📋 Kanal Sıralama — Düzenlenecek Kanalı Seç")
            .setItems(names) { _, idx ->
                val ch = channels[idx]
                val actions = arrayOf(
                    "⬆ 1. Sıraya Taşı",
                    "▲ Bir Yukarı Taşı",
                    "▼ Bir Aşağı Taşı",
                    "# Sıra Numarasına Taşı",
                    "⇄ Başka Kanalla Yer Değiştir",
                    "🗑 Listeden Sil"
                )
                AlertDialog.Builder(this)
                    .setTitle("${ch.num}. ${ch.name}")
                    .setItems(actions) { _, act ->
                        when (act) {
                            0 -> moveChannelTo(idx, 0)
                            1 -> moveChannelTo(idx, idx - 1)
                            2 -> moveChannelTo(idx, idx + 1)
                            3 -> showJumpSlotDialog(idx)
                            4 -> showSwapChannelDialog(idx)
                            5 -> {
                                if (channels.size > 1) {
                                    channels.removeAt(idx)
                                    channels.forEachIndexed { i, c -> c.num = i + 1 }
                                    currentIdx = currentIdx.coerceIn(0, channels.size - 1)
                                    saveMemory()
                                    refreshVisibleList()
                                    adapter.notifyDataSetChanged()
                                }
                            }
                        }
                    }
                    .setNegativeButton("Geri", null)
                    .show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showChannelsTab() {
        tvPanelTitle.text = "CH LIST • Türksat 42°E"
        settingsContainer.visibility = View.GONE
        channelsContainer.visibility = View.VISIBLE
        rvChannels.requestFocus()
    }

    private fun showSettingsTab() {
        val devLabel = when (deviceKind) {
            DeviceKind.TV -> "TV"
            DeviceKind.TABLET -> "Tablet"
            DeviceKind.PHONE -> "Telefon"
        }
        tvPanelTitle.text = "⚙ Ayarlar • $devLabel"
        channelsContainer.visibility = View.GONE
        settingsContainer.visibility = View.VISIBLE
        findViewById<Button>(R.id.btnBackToChannels).requestFocus()
    }

    private fun openSettingsMenu() {
        infoBanner.visibility = View.GONE
        chListPanel.visibility = View.VISIBLE
        showSettingsTab()
    }

    private fun startTkgsDialog() {
        val tvLog = TextView(this).apply {
            setPadding(36, 24, 36, 24)
            textSize = 12f
            text = "TKGS (PID 8181) başlatılıyor...\n"
        }
        val sv = ScrollView(this).apply { addView(tvLog) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("📡 TKGS Kanal Güncelleme")
            .setView(sv)
            .setNegativeButton("Kapat", null)
            .show()

        Thread {
            val found = driver.runTkgsUpdate(lnbLow, lnbHigh, diseqcPort) { msg ->
                uiHandler.post {
                    tvLog.append("$msg\n")
                    sv.post { sv.fullScroll(View.FOCUS_DOWN) }
                }
            }
            uiHandler.post {
                if (found.isNotEmpty()) {
                    channels.clear()
                    found.forEachIndexed { idx, s ->
                        channels.add(Channel(idx + 1, s.name, s.freq, s.pol, s.sr, s.sid, s.tag))
                    }
                    currentIdx = 0
                    saveMemory()
                    refreshVisibleList()
                    adapter.notifyDataSetChanged()
                    dlg.setTitle("✓ TKGS Tamamlandı (${channels.size} Kanal)")
                    tuneChannel(0)
                }
            }
        }.start()
    }

    private fun startScanDialog() {
        val tvLog = TextView(this).apply {
            setPadding(36, 24, 36, 24)
            textSize = 12f
            text = "Türksat 42.0°E TP taraması başlatılıyor...\n"
        }
        val sv = ScrollView(this).apply { addView(tvLog) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("🔍 Otomatik Uydu / TP Tarama")
            .setView(sv)
            .setNegativeButton("Kapat", null)
            .show()

        Thread {
            val found = driver.scanTurksatSample(lnbLow, lnbHigh, diseqcPort) { msg ->
                uiHandler.post {
                    tvLog.append("$msg\n")
                    sv.post { sv.fullScroll(View.FOCUS_DOWN) }
                }
            }
            uiHandler.post {
                if (found.isNotEmpty()) {
                    channels.clear()
                    found.forEachIndexed { idx, s ->
                        channels.add(Channel(idx + 1, s.name, s.freq, s.pol, s.sr, s.sid, s.tag))
                    }
                    currentIdx = 0
                    saveMemory()
                    refreshVisibleList()
                    adapter.notifyDataSetChanged()
                    dlg.setTitle("✓ Tarama Bitti (${channels.size} Kanal)")
                    tuneChannel(0)
                }
            }
        }.start()
    }

    private fun showAntennaDialog() {
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 10) }
        val etLow = EditText(this).apply { hint = "LNB Alt (9750)"; setText(lnbLow.toString()) }
        val etHigh = EditText(this).apply { hint = "LNB Üst (10600)"; setText(lnbHigh.toString()) }
        val etDis = EditText(this).apply { hint = "DiSEqC (0=Kapalı, 1-4)"; setText(diseqcPort.toString()) }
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val listOpen = chListPanel.visibility == View.VISIBLE
        when (keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP -> { stepChannel(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { stepChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> if (!listOpen) { stepChannel(1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> if (!listOpen) { stepChannel(-1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (!listOpen) { openChList(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (listOpen) { closeChList(); return true }
                showBannerBriefly(); return true
            }
            KeyEvent.KEYCODE_BACK -> if (listOpen) { closeChList(); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!listOpen) { toggleBanner(); return true }
            }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_M -> { openSettingsMenu(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun stepChannel(delta: Int) {
        if (channels.isEmpty()) return
        val next = (currentIdx + delta + channels.size) % channels.size
        tuneChannel(next)
    }

    private fun updateBannerText(ch: Channel) {
        tvChNum.text = "%04d".format(ch.num)
        tvChName.text = "${ch.name}  [${ch.tag}]"
        tvTpInfo.text = "Türksat 4A/5B/6A 42.0°E • ${ch.freq} MHz ${ch.pol} • SR ${ch.sr}"
        updateEpgUi()
    }

    private fun tuneChannel(idx: Int) {
        if (channels.isEmpty()) return
        currentIdx = idx.coerceIn(0, channels.size - 1)
        saveMemory()
        val ch = channels[currentIdx]
        updateBannerText(ch)
        if (chListPanel.visibility != View.VISIBLE) showBannerBriefly()

        if (driver.connected) {
            val mySeq = ++tuneSeq
            Thread {
                driver.setTargetSid(ch.sid)
                val st = driver.tuneTransponder(ch.freq, ch.pol, ch.sr, lnbLow, lnbHigh, diseqcPort)
                if (mySeq != tuneSeq) return@Thread
                uiHandler.post {
                    if (mySeq != tuneSeq) return@post
                    tvStrengthLbl.text = "Sinyal %${st.strengthPct}"
                    tvQualityLbl.text = "Kalite %${st.qualityPct}"
                    pbStrength.progress = st.strengthPct
                    pbQuality.progress = st.qualityPct
                    player?.apply {
                        setMediaItem(MediaItem.fromUri("http://127.0.0.1:12346/live.ts?sid=${ch.sid}&t=$mySeq"))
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
        showChannelsTab()
        adapter.notifyDataSetChanged()
        rvChannels.requestFocus()
    }
    private fun closeChList() { chListPanel.visibility = View.GONE }
    private fun toggleBanner() { if (infoBanner.visibility == View.VISIBLE) infoBanner.visibility = View.GONE else showBannerBriefly() }
    private fun showBannerBriefly() {
        if (chListPanel.visibility == View.VISIBLE) return
        infoBanner.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideBannerRun)
        uiHandler.postDelayed(hideBannerRun, 4500)
    }


    private fun updateEpgUi() {
        val ch = channels.getOrNull(currentIdx) ?: return
        val (nowT, nextT) = driver.getEpgForSid(ch.sid)
        if (nowT.isEmpty() && nextT.isEmpty()) {
            tvEpgInfo.visibility = View.GONE
        } else {
            val txt = buildString {
                if (nowT.isNotEmpty()) append("Şimdi: $nowT")
                if (nextT.isNotEmpty()) {
                    if (isNotEmpty()) append("  •  ")
                    append("Sonra: $nextT")
                }
            }
            tvEpgInfo.text = txt
            tvEpgInfo.visibility = View.VISIBLE
        }
    }

    private fun showAudioSubtitleDialog() {
        val p = player ?: return
        val tracks = p.currentTracks
        val items = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        for (g in tracks.groups) {
            if (g.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val lang = fmt.language ?: "Varsayılan"
                    val mark = if (g.isTrackSelected(i)) "✓ " else ""
                    items.add("${mark}🔊 Ses: $lang (${fmt.label ?: fmt.sampleMimeType ?: ""})")
                    actions.add {
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                            .build()
                    }
                }
            } else if (g.type == C.TRACK_TYPE_TEXT) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val lang = fmt.language ?: "Altyazı"
                    val mark = if (g.isTrackSelected(i)) "✓ " else ""
                    items.add("${mark}💬 Altyazı: $lang")
                    actions.add {
                        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                            .build()
                    }
                }
            }
        }
        items.add("🚫 Altyazıyı Kapat")
        actions.add {
            p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
        AlertDialog.Builder(this)
            .setTitle("🔊 Ses Dili & Altyazı")
            .setItems(items.toTypedArray()) { _, w -> actions[w]() }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun toggleRecording() {
        val btn = findViewById<Button>(R.id.btnSetRec)
        if (driver.isRecording) {
            driver.stopRecording()
            btn.text = "⏺ Kayıt Başlat (PVR)"
            Toast.makeText(this, "Kayıt kaydedildi: ${activeRecFile?.name ?: ""}", Toast.LENGTH_LONG).show()
            activeRecFile = null
            return
        }
        if (!driver.connected) {
            Toast.makeText(this, "Önce USB OTG cihazını bağlayın", Toast.LENGTH_SHORT).show()
            return
        }
        val ch = channels.getOrNull(currentIdx)
        val safeName = (ch?.name ?: "HazoTV").replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        val outFile = File(dir, "${safeName}_$ts.ts")
        if (driver.startRecording(outFile)) {
            activeRecFile = outFile
            btn.text = "⏹ Kaydı Durdur (KAYITTA)"
            Toast.makeText(this, "Kayıt başladı: ${outFile.name}", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Kayıt başlatılamadı", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTimeshiftDialog() {
        val p = player ?: return
        val paused = !p.playWhenReady
        val opts = arrayOf(
            if (paused) "▶ Yayını Devam Ettir" else "⏸ Yayını Duraklat",
            "⏪ 10 Saniye Geri Al",
            "⏩ 10 Saniye İleri / Canlıya Yaklaş"
        )
        AlertDialog.Builder(this)
            .setTitle("⏯ Duraklat & Geri Al (Timeshift)")
            .setItems(opts) { _, w ->
                when (w) {
                    0 -> p.playWhenReady = paused
                    1 -> p.seekTo((p.currentPosition - 10000L).coerceAtLeast(0L))
                    2 -> p.seekTo(p.currentPosition + 10000L)
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pipEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val params = PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
                enterPictureInPictureMode(params)
            } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        if (isInPictureInPictureMode) {
            infoBanner.visibility = View.GONE
            chListPanel.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(epgRefreshRun)
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        player?.release()
        driver.close()
    }

    inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.VH>() {
        inner class VH(val tv: TextView) : RecyclerView.ViewHolder(tv)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val rowH = when (deviceKind) {
                DeviceKind.PHONE -> dp(27f)
                DeviceKind.TABLET -> dp(42f)
                DeviceKind.TV -> dp(50f)
            }
            val txtSp = when (deviceKind) {
                DeviceKind.PHONE -> 10f
                DeviceKind.TABLET -> 13f
                DeviceKind.TV -> 15.5f
            }
            val mPx = if (deviceKind == DeviceKind.PHONE) dp(2f) else dp(3f)
            val pH = if (deviceKind == DeviceKind.PHONE) dp(9f) else dp(12f)
            val tv = TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowH).apply {
                    setMargins(0, mPx, 0, mPx)
                }
                setPadding(pH, 0, pH, 0)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = txtSp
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
        override fun getItemCount() = visibleChannels.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = visibleChannels[position]
            val active = (channels.getOrNull(currentIdx)?.sid == ch.sid && channels.getOrNull(currentIdx)?.num == ch.num)
            holder.tv.text = "%s%04d   %s   [%s]".format(if (active) "▶ " else "", ch.num, ch.name, ch.tag)
            holder.tv.setOnClickListener {
                val realIdx = channels.indexOfFirst { it.num == ch.num && it.sid == ch.sid }
                if (realIdx >= 0) tuneChannel(realIdx)
                closeChList()
            }
            holder.tv.setOnLongClickListener {
                val realIdx = channels.indexOfFirst { it.num == ch.num && it.sid == ch.sid }
                if (realIdx >= 0) showJumpSlotDialog(realIdx)
                true
            }
        }
    }
}
