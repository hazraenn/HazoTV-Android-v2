package com.hazotv.app

import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.os.Environment
import android.util.Rational
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.widget.FrameLayout
import android.widget.ImageView
import java.util.concurrent.Executors
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.content.ClipData
import android.content.ClipboardManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URL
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
import androidx.lifecycle.Lifecycle
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    data class Channel(
        var num: Int,
        val name: String,
        val freq: Int,
        val pol: String,
        val sr: Int,
        val sid: Int,
        val tag: String,
        var fav: String = "",
        var sat: String = "Türksat 4A/5B/6A",
        var diseqc: Int = 0
    )

    private enum class DeviceKind { PHONE, TABLET, TV }
    data class EpgReminder(val sid: Int, val channelName: String, val programTitle: String, val triggerAtMs: Long)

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
    private var searchQuery = ""
    private var selectedFavGroup = ""
    private val favGroups = arrayOf("Favoriler", "Haber", "Spor", "Sinema", "Çocuk", "Belgesel", "Müzik")
    private var visibleChannels = mutableListOf<Channel>()
    private var sleepRemainingMin = 0
    private val epgReminders = mutableListOf<EpgReminder>()
    @Volatile private var syncServerRunning = false
    private var syncServer: ServerSocket? = null

    private var currentIdx = 0
    private var prevIdx = -1
    private var aspectMode = 0
    private var seekStepSec = 10
    private var isTimeshifted = false
    private var lnbLow = 9750
    private var lnbHigh = 10600
    private var diseqcPort = 0
    private var pipEnabled = false
    private var powerSaveMode = false
    private var activeRecFile: File? = null
    @Volatile private var tuneSeq = 0
    private var deviceKind = DeviceKind.PHONE
    private var deviceProfileLabel = "Standart Android"
    private var isXiaomiOrMediaTek = false

    private lateinit var driver: KankyUsbDriver
    private lateinit var usbManager: UsbManager
    private var player: ExoPlayer? = null
    private lateinit var topBannerRow: LinearLayout
    private lateinit var infoBanner: LinearLayout
    private lateinit var centerControlsRow: LinearLayout
    private lateinit var btnCenterRewind: Button
    private lateinit var btnCenterPlayPause: Button
    private lateinit var btnCenterForward: Button
    private lateinit var btnBannerLive: Button
    private var cutoutLeft = 0
    private var cutoutTop = 0
    private var cutoutRight = 0
    private var cutoutBottom = 0
    private lateinit var chListPanel: LinearLayout
    private lateinit var channelsContainer: LinearLayout
    private lateinit var settingsContainer: LinearLayout
    private lateinit var tvPanelTitle: TextView
    private lateinit var tvBannerLogo: TextView
    private lateinit var ivBannerLogo: ImageView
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
    private lateinit var etSearchChannel: EditText
    private lateinit var btnSetSleep: Button
    private lateinit var btnSetAspect: Button
    private lateinit var btnSetSeekStep: Button
    private lateinit var btnSetTimeshift: Button
    private lateinit var btnListPrev: Button
    private val logoCache = LruCache<String, Bitmap>(120)
    private val logoFailed = HashSet<String>()
    private val logoInFlight = HashSet<String>()
    private val logoExecutor = Executors.newFixedThreadPool(3)
    private lateinit var playerView: PlayerView
    private lateinit var adapter: ChannelAdapter
    private lateinit var gestureDetector: GestureDetector
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideBannerRun = Runnable {
        topBannerRow.visibility = View.GONE
        if (player?.playWhenReady != false) {
            centerControlsRow.visibility = View.GONE
        }
    }
    private val sleepTickRun = object : Runnable {
        override fun run() {
            if (sleepRemainingMin <= 0) return
            sleepRemainingMin--
            if (sleepRemainingMin <= 0) {
                updateSleepBtn()
                Toast.makeText(this@MainActivity, "Uyku zamanlayıcısı doldu, Hazo TV kapatılıyor", Toast.LENGTH_LONG).show()
                try { driver.close() } catch (_: Exception) {}
                finishAffinity()
            } else {
                updateSleepBtn()
                uiHandler.postDelayed(this, 60_000L)
            }
        }
    }
    private val epgRefreshRun = object : Runnable {
        override fun run() {
            updateEpgUi()
            uiHandler.postDelayed(this, 3000)
        }
    }
    private val epgReminderRun = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val due = epgReminders.filter { it.triggerAtMs <= now }
            if (due.isNotEmpty()) {
                epgReminders.removeAll(due)
                val target = due.last()
                val idx = channels.indexOfFirst { it.sid == target.sid || it.name.equals(target.channelName, true) }
                if (idx >= 0) {
                    tuneChannel(idx)
                    Toast.makeText(this@MainActivity, "⏰ Hatırlatıcı: ${target.programTitle} (${target.channelName})", Toast.LENGTH_LONG).show()
                }
            }
            if (epgReminders.isNotEmpty()) uiHandler.postDelayed(this, 10_000L)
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

        topBannerRow = findViewById(R.id.topBannerRow)
        infoBanner = findViewById(R.id.infoBanner)
        centerControlsRow = findViewById(R.id.centerControlsRow)
        btnCenterRewind = findViewById<Button>(R.id.btnCenterRewind).apply {
            text = ""
            background = makeSeekDrawable(false, seekStepSec)
            setOnClickListener { seekRelative(-seekStepSec) }
        }
        btnCenterPlayPause = findViewById<Button>(R.id.btnCenterPlayPause).apply {
            text = ""
            background = makePlayPauseDrawable(true)
            setOnClickListener { togglePlayPause() }
        }
        btnCenterForward = findViewById<Button>(R.id.btnCenterForward).apply {
            text = ""
            background = makeSeekDrawable(true, seekStepSec)
            setOnClickListener { seekRelative(seekStepSec) }
        }
        btnBannerLive = findViewById<Button>(R.id.btnBannerLive).apply {
            text = ""
            background = makeLiveIslandDrawable()
            setOnClickListener { jumpToLiveEdge() }
        }
        chListPanel = findViewById(R.id.chListPanel)
        channelsContainer = findViewById(R.id.channelsContainer)
        settingsContainer = findViewById(R.id.settingsContainer)
        tvPanelTitle = findViewById(R.id.tvPanelTitle)
        tvBannerLogo = findViewById(R.id.tvBannerLogo)
        ivBannerLogo = findViewById(R.id.ivBannerLogo)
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
        etSearchChannel = findViewById<EditText>(R.id.etSearchChannel).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14f).toFloat()
                setColor(Color.parseColor("#6AF8FAFC"))
                setStroke(dp(1f), Color.parseColor("#AAFFFFFF"))
            }
            setPadding(dp(10f), dp(2f), dp(8f), dp(2f))
        }
        btnSetSleep = findViewById(R.id.btnSetSleep)
        btnSetAspect = findViewById(R.id.btnSetAspect)
        btnSetSeekStep = findViewById(R.id.btnSetSeekStep)
        btnSetTimeshift = findViewById(R.id.btnSetTimeshift)
        btnListPrev = findViewById(R.id.btnListPrev)

        applyResponsiveLayout()
        val rootView = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            if (cut.left != cutoutLeft || cut.top != cutoutTop || cut.right != cutoutRight || cut.bottom != cutoutBottom) {
                cutoutLeft = cut.left
                cutoutTop = cut.top
                cutoutRight = cut.right
                cutoutBottom = cut.bottom
                applyResponsiveLayout()
            }
            insets
        }
        ViewCompat.requestApplyInsets(rootView)
        loadMemory()
        updateSeekStepUi()
        refreshVisibleList()
        updatePrevChannelBtn()

        for (bid in intArrayOf(
            R.id.btnCloseList, R.id.btnFilterAll, R.id.btnFilterFhd, R.id.btnFilterHd, R.id.btnFilter4k, R.id.btnFilterFav,
            R.id.btnListUp, R.id.btnListDown, R.id.btnListJump, R.id.btnListMenu,
            R.id.btnBackToChannels, R.id.btnListPrev, R.id.btnSetAspect, R.id.btnSetEpgReminder, R.id.btnSetAudioSub, R.id.btnSetRec, R.id.btnSetTimeshift, R.id.btnSetSeekStep, R.id.btnSetPip,
            R.id.btnSetTkgs, R.id.btnSetScan, R.id.btnSetSort, R.id.btnSetHazoList, R.id.btnSetMultiSat,
            R.id.btnSetSync, R.id.btnSetPowerSave, R.id.btnSetSleep,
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
        findViewById<Button>(R.id.btnFilterFav).apply {
            setOnClickListener { setFilter("FAV") }
            setOnLongClickListener { showFavGroupFilterDialog(); true }
        }
        etSearchChannel.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim() ?: ""
                refreshVisibleList()
                adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        findViewById<Button>(R.id.btnListUp).setOnClickListener { moveSelectedChannel(-1) }
        findViewById<Button>(R.id.btnListDown).setOnClickListener { moveSelectedChannel(1) }
        findViewById<Button>(R.id.btnListJump).setOnClickListener { showJumpSlotDialog(currentIdx) }
        findViewById<Button>(R.id.btnListMenu).setOnClickListener { showSettingsTab() }
        findViewById<Button>(R.id.btnBackToChannels).setOnClickListener { showChannelsTab() }
        btnListPrev.setOnClickListener { switchToPrevChannel() }
        btnSetAspect.setOnClickListener { cycleAspectMode() }
        findViewById<Button>(R.id.btnSetEpgReminder).setOnClickListener { showEpgReminderDialog() }
        tvEpgInfo.setOnClickListener { showEpgReminderDialog() }
        findViewById<Button>(R.id.btnSetAudioSub).setOnClickListener { showAudioSubtitleDialog() }
        findViewById<Button>(R.id.btnSetRec).setOnClickListener { toggleRecording() }
        btnSetTimeshift.setOnClickListener { showTimeshiftDialog() }
        btnSetSeekStep.setOnClickListener { showSeekStepDialog() }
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
        findViewById<Button>(R.id.btnSetHazoList).setOnClickListener { applyHazoChannelOrder() }
        findViewById<Button>(R.id.btnSetMultiSat).setOnClickListener { showMultiSatDialog() }
        findViewById<Button>(R.id.btnSetSync).setOnClickListener { showSyncDialog() }
        btnSetSleep.setOnClickListener { showSleepTimerDialog() }
        findViewById<Button>(R.id.btnSetPowerSave).apply {
            text = if (powerSaveMode) "🔋 Pil Tasarrufu: Açık" else "🔋 Pil Tasarrufu: Kapalı"
            setOnClickListener {
                powerSaveMode = !powerSaveMode
                driver.powerSaveMode = powerSaveMode
                saveMemory()
                text = if (powerSaveMode) "🔋 Pil Tasarrufu: Açık" else "🔋 Pil Tasarrufu: Kapalı"
                        Toast.makeText(
                    this@MainActivity,
                    if (powerSaveMode) "Pil Tasarrufu açıldı (düşük CPU/EPG kapalı)" else "Pil Tasarrufu kapatıldı",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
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
                .setMessage(
                    "Cihaz Profili: $deviceProfileLabel\n" +
                    "Ses Çözücü: ${if (isFfmpegAvailable()) "FFmpeg (MP2 / AC3 / E-AC3 / AAC)" else "Yalnızca Sistem MediaCodec"}\n" +
                    "Ses İzleri: ${getAudioTracksSummary()}\n\n" +
                    driver.getDiagnostics(usbManager)
                )
                .setPositiveButton("Yeniden Dene") { _, _ -> driver.close(); tryConnectUsb() }
                .setNegativeButton("Kapat", null)
                .show()
        }

        adapter = ChannelAdapter()
        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = adapter
        infoBanner.setOnClickListener { openSettingsMenu() }

        val pv = findViewById<PlayerView>(R.id.playerView)
        playerView = pv
        applyAspectMode()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (isXiaomiOrMediaTek) 1500 else 1200, 15000, 250, 500)
            .setBackBuffer(60000, true)
            .build()
        val renderersFactory = DefaultRenderersFactory(this)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableAudioTrackPlaybackParams(false)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        player = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttrs, true)
            .setHandleAudioBecomingNoisy(true)
            .build().also { exo ->
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setPreferredAudioLanguages("tur", "tr", "eng", "en")
                    .setMaxAudioChannelCount(if (deviceKind == DeviceKind.PHONE) 2 else 6)
                    .setAudioOffloadPreferences(
                        androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences.Builder()
                            .setAudioOffloadMode(androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED)
                            .build()
                    )
                    .build()
                exo.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
                exo.volume = 1.0f
                pv.player = exo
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
                    val topGuard = dp(60f).toFloat()
                    val bottomGuard = resources.displayMetrics.heightPixels - dp(44f).toFloat()
                    // Ignore swipes starting at the top (Quick Settings) or bottom (system nav gesture) edge
                    if (e1.y < topGuard || e1.y > bottomGuard) {
                        return false
                    }
                    stepChannel(if (dy < 0) 1 else -1)
                    return true
                }
                return false
            }
        })

        driver = KankyUsbDriver(this).also { it.powerSaveMode = powerSaveMode }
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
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
        deviceKind = if (uiMode.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            DeviceKind.TV
        } else {
            val swDp = resources.configuration.smallestScreenWidthDp
            if (swDp >= 600) DeviceKind.TABLET else DeviceKind.PHONE
        }

        val mfr = (Build.MANUFACTURER ?: "").lowercase(Locale.ROOT)
        val model = Build.MODEL ?: "Cihaz"
        val hw = ((Build.HARDWARE ?: "") + " " + (Build.BOARD ?: "")).lowercase(Locale.ROOT)
        val isXiaomi = mfr.contains("xiaomi") || mfr.contains("redmi") || mfr.contains("poco")
        val isMtk = hw.contains("mt") || hw.contains("mediatek") || hw.contains("dimensity")
        isXiaomiOrMediaTek = isXiaomi || isMtk
        deviceProfileLabel = when {
            isXiaomi && isMtk -> "$model (Xiaomi/MediaTek Ses Uyumu)"
            isXiaomi -> "$model (Xiaomi/HyperOS Uyumu)"
            isMtk -> "$model (MediaTek Ses Uyumu)"
            deviceKind == DeviceKind.TV -> "$model (Android TV)"
            else -> "$model (${if (deviceKind == DeviceKind.TABLET) "Tablet" else "Telefon"})"
        }
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun applyResponsiveLayout() {
        val dm = resources.displayMetrics
        val panelLp = chListPanel.layoutParams as ViewGroup.MarginLayoutParams
        val topRowLp = topBannerRow.layoutParams as ViewGroup.MarginLayoutParams
        val bannerLp = infoBanner.layoutParams as ViewGroup.MarginLayoutParams

        when (deviceKind) {
            DeviceKind.PHONE -> {
                val w = (dm.widthPixels * 0.29f).toInt().coerceIn(dp(185f), dp(225f))
                panelLp.width = w
                panelLp.setMargins(dp(8f), dp(6f), dp(8f), dp(6f))
                chListPanel.setPadding(dp(7f), dp(6f), dp(7f), dp(5f))
                bannerLp.width = (dm.widthPixels * 0.58f).toInt().coerceIn(dp(330f), dp(470f))
                bannerLp.setMargins(0, 0, 0, 0)
                topRowLp.setMargins(dp(10f), dp(6f), dp(10f), dp(6f))
                infoBanner.setPadding(dp(12f), dp(6f), dp(14f), dp(6f))
                findViewById<View>(R.id.signalCol).layoutParams.width = dp(122f)
                tvChNum.textSize = 14.5f
                tvChNum.setPadding(0, 0, dp(8f), 0)
                tvChName.textSize = 11.5f
                tvTpInfo.textSize = 8.5f
                tvStrengthLbl.textSize = 8.5f
                tvQualityLbl.textSize = 8.5f
                tvUsbStatus.textSize = 8.5f
                for (bid in intArrayOf(
                    R.id.btnFilterAll, R.id.btnFilterFhd, R.id.btnFilterHd, R.id.btnFilter4k, R.id.btnFilterFav,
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
                bannerLp.setMargins(0, 0, 0, 0)
                topRowLp.setMargins(dp(18f), dp(16f), dp(18f), dp(16f))
                tvChNum.textSize = 26f
                tvChName.textSize = 17f
                tvTpInfo.textSize = 12f
            }
            DeviceKind.TV -> {
                panelLp.width = dp(380f)
                panelLp.setMargins(dp(24f), dp(22f), dp(24f), dp(22f))
                bannerLp.setMargins(0, 0, 0, 0)
                topRowLp.setMargins(dp(28f), dp(22f), dp(28f), dp(22f))
                tvChNum.textSize = 32f
                tvChName.textSize = 20f
                tvTpInfo.textSize = 13f
            }
        }
        panelLp.setMargins(
            panelLp.leftMargin + cutoutLeft,
            panelLp.topMargin + cutoutTop,
            panelLp.rightMargin + cutoutRight,
            panelLp.bottomMargin + cutoutBottom
        )
        val symSide = maxOf(cutoutLeft, cutoutRight)
        if (deviceKind == DeviceKind.PHONE) {
            topRowLp.setMargins(
                dp(8f) + symSide,
                topRowLp.topMargin + cutoutTop,
                dp(8f) + symSide,
                topRowLp.bottomMargin + cutoutBottom
            )
        } else {
            topRowLp.setMargins(
                topRowLp.leftMargin + cutoutLeft,
                topRowLp.topMargin + cutoutTop,
                topRowLp.rightMargin + cutoutRight,
                topRowLp.bottomMargin + cutoutBottom
            )
        }
        chListPanel.layoutParams = panelLp
        topBannerRow.layoutParams = topRowLp
        infoBanner.layoutParams = bannerLp
    }

    override fun onStart() {
        super.onStart()
        if (driver.connected && !driver.streaming) {
            driver.startStreamServer()
            tuneChannel(currentIdx)
        }
        uiHandler.removeCallbacks(epgRefreshRun)
        if (!powerSaveMode) uiHandler.postDelayed(epgRefreshRun, 2500)
    }

    override fun onStop() {
        super.onStop()
        val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
        if (!inPip && !driver.isRecording) {
            uiHandler.removeCallbacks(epgRefreshRun)
            player?.playWhenReady = false
            player?.pause()
            if (driver.streaming) driver.stopStreamServer()
        }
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
            addState(intArrayOf(), pill("#6AF8FAFC", "#AAFFFFFF", 2))
        }
    }

    private fun setFilter(tag: String) {
        filterTag = tag
        if (tag != "FAV") selectedFavGroup = ""
        refreshVisibleList()
        adapter.notifyDataSetChanged()
    }

    private fun refreshVisibleList() {
        val q = normalizeTr(searchQuery)
        visibleChannels = channels.filter { ch ->
            val tagOk = when (filterTag) {
                "ALL" -> true
                "FAV" -> ch.fav.isNotEmpty() && (selectedFavGroup.isEmpty() || ch.fav.equals(selectedFavGroup, true))
                else -> ch.tag.equals(filterTag, ignoreCase = true)
            }
            val qOk = q.isEmpty() || normalizeTr(ch.name).contains(q) || ch.num.toString().contains(q)
            tagOk && qOk
        }.toMutableList()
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
        powerSaveMode = prefs.getBoolean("power_save", false)
        aspectMode = prefs.getInt("aspect_mode", 0)
        seekStepSec = prefs.getInt("seek_step_sec", 10).let { if (it in listOf(5, 10, 15, 20)) it else 10 }
        prevIdx = prefs.getInt("prev_idx", -1)
        val savedJson = prefs.getString("channels_json", null)
        if (!savedJson.isNullOrEmpty()) {
            try {
                val arr = JSONArray(savedJson)
                if (arr.length() > 0) {
                    channels.clear()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        channels.add(Channel(
                            o.getInt("num"),
                            o.getString("name"),
                            o.getInt("freq"),
                            o.getString("pol"),
                            o.getInt("sr"),
                            o.getInt("sid"),
                            o.optString("tag", "HD"),
                            o.optString("fav", ""),
                            o.optString("sat", "Türksat 4A/5B/6A"),
                            o.optInt("diseqc", 0)
                        ))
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
                put("fav", c.fav); put("sat", c.sat); put("diseqc", c.diseqc)
            })
        }
        getSharedPreferences("hazo_prefs", MODE_PRIVATE).edit()
            .putInt("last_idx", currentIdx)
            .putInt("lnb_low", lnbLow)
            .putInt("lnb_high", lnbHigh)
            .putInt("diseqc", diseqcPort)
            .putBoolean("pip_enabled", pipEnabled)
            .putBoolean("power_save", powerSaveMode)
            .putInt("aspect_mode", aspectMode)
            .putInt("seek_step_sec", seekStepSec)
            .putInt("prev_idx", prevIdx)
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
        applyChannelLogo(tvBannerLogo, ivBannerLogo, ch.name)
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
        topBannerRow.visibility = View.GONE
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
            KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_DEL -> { switchToPrevChannel(); return true }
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
        tvTpInfo.text = "${ch.sat} • ${ch.freq} MHz ${ch.pol} • SR ${ch.sr}"
        updateEpgUi()
    }

    private fun tuneChannel(idx: Int) {
        if (channels.isEmpty()) return
        val newIdx = idx.coerceIn(0, channels.size - 1)
        if (newIdx != currentIdx) {
            prevIdx = currentIdx
        }
        currentIdx = newIdx
        updatePrevChannelBtn()
        saveMemory()
        val ch = channels[currentIdx]
        updateBannerText(ch)
        if (chListPanel.visibility != View.VISIBLE) showBannerBriefly()

        if (driver.connected) {
            val mySeq = ++tuneSeq
            Thread {
                driver.setTargetSid(ch.sid)
                val port = if (ch.diseqc > 0) ch.diseqc else diseqcPort
                val st = driver.tuneTransponder(ch.freq, ch.pol, ch.sr, lnbLow, lnbHigh, port)
                if (mySeq != tuneSeq) return@Thread
                uiHandler.post {
                    if (mySeq != tuneSeq) return@post
                    tvStrengthLbl.text = "Sinyal %${st.strengthPct}"
                    tvQualityLbl.text = "Kalite %${st.qualityPct}"
                    pbStrength.progress = st.strengthPct
                    pbQuality.progress = st.qualityPct
                    player?.apply {
                        isTimeshifted = false
                        setMediaItem(MediaItem.fromUri("http://127.0.0.1:12346/live.ts?sid=${ch.sid}&t=$mySeq"))
                        prepare()
                        playWhenReady = true
                    }
                }
            }.start()
        }
    }

    private fun openChList() {
        topBannerRow.visibility = View.GONE
        centerControlsRow.visibility = View.GONE
        chListPanel.visibility = View.VISIBLE
        showChannelsTab()
        adapter.notifyDataSetChanged()
        rvChannels.requestFocus()
    }
    private fun closeChList() { chListPanel.visibility = View.GONE }
    private fun makePlayPauseDrawable(isPlaying: Boolean): Drawable = object : Drawable() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A8F8FAFC")
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f).toFloat()
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.FILL
        }
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = minOf(b.width(), b.height()) / 2f - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)

            if (isPlaying) {
                // Two symmetrical vertical bars (Pause)
                val barW = r * 0.24f
                val barH = r * 0.78f
                val gap = r * 0.22f
                val cr = barW * 0.35f
                canvas.drawRoundRect(cx - gap / 2f - barW, cy - barH / 2f, cx - gap / 2f, cy + barH / 2f, cr, cr, iconPaint)
                canvas.drawRoundRect(cx + gap / 2f, cy - barH / 2f, cx + gap / 2f + barW, cy + barH / 2f, cr, cr, iconPaint)
            } else {
                // Optically centered equilateral Play triangle (shifted slightly right for visual balance)
                val h = r * 0.80f
                val w = h * 0.86f
                val leftX = cx - w * 0.38f
                val rightX = leftX + w
                val path = Path().apply {
                    moveTo(leftX, cy - h / 2f)
                    lineTo(leftX, cy + h / 2f)
                    lineTo(rightX, cy)
                    close()
                }
                canvas.drawPath(path, iconPaint)
            }
        }
        override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; strokePaint.alpha = alpha; iconPaint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { iconPaint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun updateCenterPlayPauseIcon() {
        if (!::btnCenterPlayPause.isInitialized) return
        val playing = player?.playWhenReady ?: true
        btnCenterPlayPause.text = ""
        btnCenterPlayPause.background = makePlayPauseDrawable(playing)
    }

    private fun togglePlayPause() {
        val p = player ?: return
        val willPlay = !p.playWhenReady
        p.playWhenReady = willPlay
        updateCenterPlayPauseIcon()
        if (willPlay) {
            showBannerBriefly()
        } else {
            isTimeshifted = true
            uiHandler.removeCallbacks(hideBannerRun)
            centerControlsRow.visibility = View.VISIBLE
            topBannerRow.visibility = View.VISIBLE
        }
    }

    private fun toggleBanner() {
        if (topBannerRow.visibility == View.VISIBLE && player?.playWhenReady != false) {
            topBannerRow.visibility = View.GONE
            centerControlsRow.visibility = View.GONE
        } else {
            showBannerBriefly()
        }
    }

    private fun showBannerBriefly() {
        if (chListPanel.visibility == View.VISIBLE) return
        updateCenterPlayPauseIcon()
        topBannerRow.visibility = View.VISIBLE
        centerControlsRow.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideBannerRun)
        if (player?.playWhenReady != false) {
            uiHandler.postDelayed(hideBannerRun, 4500)
        }
    }

    private fun makeLiveIslandDrawable(): Drawable = object : Drawable() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#5CF8FAFC")
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D9FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f).toFloat()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#DC2626")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = minOf(b.width(), b.height()) / 2f - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)
            canvas.drawCircle(cx, cy - r * 0.24f, r * 0.17f, dotPaint)
            textPaint.textSize = r * 0.38f
            canvas.drawText("CANLI", cx, cy + r * 0.42f, textPaint)
        }
        override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; strokePaint.alpha = alpha; dotPaint.alpha = alpha; textPaint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { dotPaint.colorFilter = cf; textPaint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun makeSeekDrawable(isForward: Boolean, seconds: Int): Drawable = object : Drawable() {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A8F8FAFC")
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E6FFFFFF")
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f).toFloat()
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = minOf(b.width(), b.height()) / 2f - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, strokePaint)

            // Crisp double chevron arrows in upper half
            val triCy = cy - r * 0.22f
            val h = r * 0.44f
            val w = h * 0.80f
            if (isForward) {
                val p1 = Path().apply {
                    moveTo(cx - w * 0.92f, triCy - h / 2f)
                    lineTo(cx - w * 0.92f, triCy + h / 2f)
                    lineTo(cx - w * 0.06f, triCy)
                    close()
                }
                val p2 = Path().apply {
                    moveTo(cx + w * 0.06f, triCy - h / 2f)
                    lineTo(cx + w * 0.06f, triCy + h / 2f)
                    lineTo(cx + w * 0.92f, triCy)
                    close()
                }
                canvas.drawPath(p1, iconPaint)
                canvas.drawPath(p2, iconPaint)
            } else {
                val p1 = Path().apply {
                    moveTo(cx + w * 0.92f, triCy - h / 2f)
                    lineTo(cx + w * 0.92f, triCy + h / 2f)
                    lineTo(cx + w * 0.06f, triCy)
                    close()
                }
                val p2 = Path().apply {
                    moveTo(cx - w * 0.06f, triCy - h / 2f)
                    lineTo(cx - w * 0.06f, triCy + h / 2f)
                    lineTo(cx - w * 0.92f, triCy)
                    close()
                }
                canvas.drawPath(p1, iconPaint)
                canvas.drawPath(p2, iconPaint)
            }

            textPaint.textSize = r * 0.56f
            val label = if (isForward) "+$seconds" else "-$seconds"
            canvas.drawText(label, cx, cy + r * 0.48f, textPaint)
        }
        override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha; strokePaint.alpha = alpha; iconPaint.alpha = alpha; textPaint.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { iconPaint.colorFilter = cf; textPaint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun updateSeekStepUi() {
        if (::btnCenterRewind.isInitialized) {
            btnCenterRewind.background = makeSeekDrawable(false, seekStepSec)
            btnCenterRewind.contentDescription = "$seekStepSec saniye geri"
        }
        if (::btnCenterForward.isInitialized) {
            btnCenterForward.background = makeSeekDrawable(true, seekStepSec)
            btnCenterForward.contentDescription = "$seekStepSec saniye ileri"
        }
        if (::btnSetSeekStep.isInitialized) {
            btnSetSeekStep.text = "⏩ Geri/İleri Adımı: $seekStepSec sn"
        }
        if (::btnSetTimeshift.isInitialized) {
            btnSetTimeshift.text = "⏯ Duraklat / ⏪ ${seekStepSec}sn Geri"
        }
    }

    private fun seekRelative(deltaSec: Int) {
        val p = player ?: return
        val cur = p.currentPosition.coerceAtLeast(0L)
        val deltaMs = deltaSec * 1000L
        val bufEnd = p.bufferedPosition.coerceAtLeast(cur)
        if (deltaMs < 0L) {
            if (cur <= 500L) {
                Toast.makeText(this, "Yeterli geri alma önbelleği yok", Toast.LENGTH_SHORT).show()
                showBannerBriefly()
                return
            }
            val target = (cur + deltaMs).coerceAtLeast(0L)
            isTimeshifted = true
            p.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
            p.seekTo(target)
            showBannerBriefly()
        } else {
            val target = cur + deltaMs
            if (bufEnd <= cur + 1500L || target >= bufEnd - 1000L) {
                jumpToLiveEdge()
                return
            }
            p.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
            p.seekTo(target)
            showBannerBriefly()
        }
    }

    private fun jumpToLiveEdge() {
        val p = player ?: return
        val ch = channels.getOrNull(currentIdx)
        isTimeshifted = false
        if (driver.connected && ch != null) {
            val mySeq = ++tuneSeq
            p.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
            p.setMediaItem(MediaItem.fromUri("http://127.0.0.1:12346/live.ts?sid=${ch.sid}&live=$mySeq"))
            p.prepare()
            p.playWhenReady = true
        } else {
            p.seekToDefaultPosition()
            p.playWhenReady = true
        }
        updateCenterPlayPauseIcon()
        Toast.makeText(this, "Canlı yayına dönüldü", Toast.LENGTH_SHORT).show()
        showBannerBriefly()
    }

    private fun showSeekStepDialog() {
        val steps = intArrayOf(5, 10, 15, 20)
        val labels = steps.map { "$it sn" }.toTypedArray()
        val checked = steps.indexOf(seekStepSec).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("⏩ Geri / İleri Sarma Süresi")
            .setSingleChoiceItems(labels, checked) { dlg, which ->
                seekStepSec = steps[which]
                saveMemory()
                updateSeekStepUi()
                Toast.makeText(this, "Sarma adımı: $seekStepSec sn", Toast.LENGTH_SHORT).show()
                dlg.dismiss()
            }
            .setNegativeButton("İptal", null)
            .show()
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

    private fun aspectLabel(): String = when (aspectMode) {
        1 -> "Doldur"
        2 -> "Yakınlaştır"
        3 -> "Genişlet"
        else -> "Sığdır"
    }

    private fun applyAspectMode() {
        val mode = when (aspectMode) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            3 -> AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        if (::playerView.isInitialized) {
            playerView.resizeMode = mode
        }
        if (::btnSetAspect.isInitialized) {
            btnSetAspect.text = "📐 En-Boy: ${aspectLabel()}"
        }
    }

    private fun cycleAspectMode() {
        aspectMode = (aspectMode + 1) % 4
        applyAspectMode()
        saveMemory()
        Toast.makeText(this, "En-Boy Oranı: ${aspectLabel()}", Toast.LENGTH_SHORT).show()
    }

    private fun updatePrevChannelBtn() {
        if (!::btnListPrev.isInitialized) return
        val prev = channels.getOrNull(prevIdx)
        btnListPrev.text = if (prev != null && prevIdx != currentIdx) {
            "↩ ${prev.num}"
        } else {
            "↩ Son"
        }
        btnListPrev.contentDescription = prev?.let { "Son kanal: ${it.num}. ${it.name}" } ?: "Son kanala dön"
    }

    private fun switchToPrevChannel() {
        if (prevIdx in channels.indices && prevIdx != currentIdx) {
            val target = prevIdx
            tuneChannel(target)
            closeChList()
        } else {
            Toast.makeText(this, "Önceki kanal bulunmuyor", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isFfmpegAvailable(): Boolean = runCatching {
        Class.forName("androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer")
        true
    }.getOrDefault(false)

    private fun getAudioTracksSummary(): String {
        val p = player ?: return "Yok"
        val out = mutableListOf<String>()
        for (g in p.currentTracks.groups) {
            if (g.type == C.TRACK_TYPE_AUDIO) {
                for (i in 0 until g.length) {
                    val fmt = g.getTrackFormat(i)
                    val mark = if (g.isTrackSelected(i)) "✓" else ""
                    out.add("${mark}${fmt.sampleMimeType ?: "?"} (${fmt.language ?: "-"}, ${fmt.channelCount}ch)")
                }
            }
        }
        return if (out.isEmpty()) "Bulunamadı" else out.joinToString(", ")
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
            "⏪ $seekStepSec Saniye Geri Al",
            "⏩ $seekStepSec Saniye İleri Al",
            "● Canlı Yayına Dön",
            "⚙ Sarma Süresini Ayarla ($seekStepSec sn)"
        )
        AlertDialog.Builder(this)
            .setTitle("⏯ Duraklat & Geri Al (Timeshift)")
            .setItems(opts) { _, w ->
                when (w) {
                    0 -> togglePlayPause()
                    1 -> seekRelative(-seekStepSec)
                    2 -> seekRelative(seekStepSec)
                    3 -> jumpToLiveEdge()
                    4 -> showSeekStepDialog()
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
            topBannerRow.visibility = View.GONE
            chListPanel.visibility = View.GONE
            centerControlsRow.visibility = View.GONE
        } else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            uiHandler.removeCallbacks(epgRefreshRun)
            player?.playWhenReady = false
            player?.pause()
            player?.stop()
            if (!driver.isRecording && driver.streaming) {
                driver.stopStreamServer()
            }
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(epgRefreshRun)
        uiHandler.removeCallbacks(sleepTickRun)
        uiHandler.removeCallbacks(epgReminderRun)
        stopSyncServer()
        try { logoExecutor.shutdownNow() } catch (_: Exception) {}
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        player?.release()
        driver.close()
    }


    private fun normalizeTr(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s.uppercase(Locale.ROOT)) {
            sb.append(when (c) {
                'İ', 'I', 'ı' -> 'I'
                'Ş', 'ş' -> 'S'
                'Ç', 'ç' -> 'C'
                'Ğ', 'ğ' -> 'G'
                'Ü', 'ü' -> 'U'
                'Ö', 'ö' -> 'O'
                else -> c
            })
        }
        return sb.toString().replace(Regex("[^A-Z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
    }

    private fun applyHazoChannelOrder() {
        val hazoOrder = listOf(
            listOf("TRT 1 HD", "TRT 1"),
            listOf("TRT HABER HD", "TRT HABER"),
            listOf("TRT MUZIK HD", "TRT MUZIK"),
            listOf("TRT COCUK HD", "TRT COCUK"),
            listOf("KANAL 7 HD", "KANAL 7"),
            listOf("NOW HD", "NOW", "FOX HD"),
            listOf("KANAL D HD", "KANAL D"),
            listOf("STAR TV HD", "STAR TV"),
            listOf("SHOW HD", "SHOW TV HD", "SHOW TV"),
            listOf("ATV HD", "ATV"),
            listOf("A HABER HD", "A HABER"),
            listOf("TGRT HABER HD", "TGRT HABER"),
            listOf("CNN TURK HD", "CNN TURK"),
            listOf("SHOW MAX HD", "SHOWMAX HD", "SHOW MAX"),
            listOf("A2 HD", "A2"),
            listOf("TV 2 HD", "TEVE2 HD", "TEVE 2 HD", "TEVE2", "TV 2"),
            listOf("ORDU ALTAS TV", "ORDU ALTAS", "ALTAS TV"),
            listOf("360 HD", "360"),
            listOf("BEYAZ TV HD", "BEYAZ TV"),
            listOf("TLC HD", "TLC"),
            listOf("DMAX HD", "DMAX"),
            listOf("CARTOON NETWORK"),
            listOf("MINIKA COCUK"),
            listOf("MINIKA GO")
        )
        val remaining = channels.toMutableList()
        val ordered = mutableListOf<Channel>()
        var matched = 0
        for (aliases in hazoOrder) {
            var foundIdx = -1
            for (alias in aliases) {
                foundIdx = remaining.indexOfFirst { normalizeTr(it.name) == alias }
                if (foundIdx >= 0) break
            }
            if (foundIdx < 0) {
                for (alias in aliases) {
                    foundIdx = remaining.indexOfFirst { normalizeTr(it.name).contains(alias) }
                    if (foundIdx >= 0) break
                }
            }
            if (foundIdx >= 0) {
                ordered.add(remaining.removeAt(foundIdx))
                matched++
            }
        }
        ordered.addAll(remaining)
        channels.clear()
        ordered.forEachIndexed { i, ch ->
            ch.num = i + 1
            channels.add(ch)
        }
        currentIdx = 0
        saveMemory()
        refreshVisibleList()
        adapter.notifyDataSetChanged()
        showChannelsTab()
        Toast.makeText(this, "HAZO Kanal Listesi uygulandı ($matched/24 kanal eşleşti)", Toast.LENGTH_LONG).show()
    }

    private fun showFavGroupFilterDialog() {
        val opts = arrayOf("★ Tüm Favoriler") + favGroups
        AlertDialog.Builder(this)
            .setTitle("⭐ Favori Grubu Seç")
            .setItems(opts) { _, w ->
                selectedFavGroup = if (w == 0) "" else favGroups[w - 1]
                setFilter("FAV")
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showChannelQuickActions(idx: Int) {
        if (idx !in channels.indices) return
        val ch = channels[idx]
        val opts = arrayOf("⭐ Favori Grubuna Ekle / Çıkar", "# Sıra Numarasını Değiştir", "⇄ Başka Kanalla Yer Değiştir")
        AlertDialog.Builder(this)
            .setTitle("${ch.num}. ${ch.name}")
            .setItems(opts) { _, w ->
                when (w) {
                    0 -> showAssignFavDialog(idx)
                    1 -> showJumpSlotDialog(idx)
                    2 -> showSwapChannelDialog(idx)
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showAssignFavDialog(idx: Int) {
        if (idx !in channels.indices) return
        val ch = channels[idx]
        val opts = favGroups + arrayOf("🚫 Favoriden Çıkar")
        AlertDialog.Builder(this)
            .setTitle("⭐ ${ch.name} — Favori Grubu")
            .setItems(opts) { _, w ->
                ch.fav = if (w < favGroups.size) favGroups[w] else ""
                saveMemory()
                refreshVisibleList()
                adapter.notifyDataSetChanged()
                Toast.makeText(this, if (ch.fav.isEmpty()) "Favoriden çıkarıldı" else "${ch.fav} grubuna eklendi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun updateSleepBtn() {
        btnSetSleep.text = if (sleepRemainingMin > 0) {
            "⏱ Uyku Zamanlayıcısı: $sleepRemainingMin dk"
        } else {
            "⏱ Uyku Zamanlayıcısı: Kapalı"
        }
    }

    private fun showSleepTimerDialog() {
        val labels = arrayOf("Kapalı", "15 Dakika", "30 Dakika", "45 Dakika", "60 Dakika", "90 Dakika", "120 Dakika")
        val mins = intArrayOf(0, 15, 30, 45, 60, 90, 120)
        AlertDialog.Builder(this)
            .setTitle("⏱ Uyku Zamanlayıcısı")
            .setItems(labels) { _, w ->
                uiHandler.removeCallbacks(sleepTickRun)
                sleepRemainingMin = mins[w]
                updateSleepBtn()
                if (sleepRemainingMin > 0) {
                    uiHandler.postDelayed(sleepTickRun, 60_000L)
                    Toast.makeText(this, "Uygulama $sleepRemainingMin dakika sonra kapanacak", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Uyku zamanlayıcısı kapatıldı", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showMultiSatDialog() {
        val allSats = driver.loadSatellites()
        if (allSats.isEmpty()) {
            Toast.makeText(this, "Uydu veritabanı yüklenemedi", Toast.LENGTH_SHORT).show()
            return
        }
        val names = allSats.map { "${it.name} (${it.tps.size} TP)" }.toTypedArray()
        val checked = BooleanArray(allSats.size) { i ->
            allSats[i].name.contains("Türksat", true) || allSats[i].name.contains("Turksat", true)
        }
        AlertDialog.Builder(this)
            .setTitle("🛰️ Çoklu Uydu Seçimi (${allSats.size} Uydu)")
            .setMultiChoiceItems(names, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("DiSEqC & Tara") { _, _ ->
                val selected = allSats.filterIndexed { i, _ -> checked[i] }
                if (selected.isEmpty()) {
                    Toast.makeText(this, "En az 1 uydu seçin", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                askMultiSatDiseqcAndScan(selected)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun askMultiSatDiseqcAndScan(selected: List<KankyUsbDriver.SatelliteDef>) {
        val lay = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(36, 16, 36, 8) }
        val editors = mutableListOf<Pair<KankyUsbDriver.SatelliteDef, EditText>>()
        selected.forEachIndexed { idx, sat ->
            val tv = TextView(this).apply { text = "${sat.name} — DiSEqC Port (0=Kapalı, 1-4):"; textSize = 12f }
            val et = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText((if (idx == 0 && diseqcPort > 0) diseqcPort else if (selected.size > 1) (idx + 1).coerceAtMost(4) else diseqcPort).toString())
            }
            lay.addView(tv); lay.addView(et)
            editors.add(sat to et)
        }
        val sv = ScrollView(this).apply { addView(lay) }
        AlertDialog.Builder(this)
            .setTitle("DiSEqC Port Ataması")
            .setView(sv)
            .setPositiveButton("Taramayı Başlat") { _, _ ->
                val plan = editors.map { (sat, et) ->
                    Triple(sat, (et.text.toString().toIntOrNull() ?: 0).coerceIn(0, 4), sat.lnbLow)
                }
                runMultiSatScan(plan)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun runMultiSatScan(plan: List<Triple<KankyUsbDriver.SatelliteDef, Int, Int>>) {
        val tvLog = TextView(this).apply {
            setPadding(36, 24, 36, 24)
            textSize = 12f
            text = "Çoklu uydu taraması başlatılıyor (${plan.size} uydu)...\n"
        }
        val sv = ScrollView(this).apply { addView(tvLog) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("🛰️ Çoklu Uydu Tarama")
            .setView(sv)
            .setNegativeButton("Kapat", null)
            .show()

        Thread {
            val allFound = mutableListOf<Channel>()
            val seen = HashSet<String>()
            for ((sat, port, _) in plan) {
                val found = driver.scanSatellite(sat.name, sat.tps, sat.lnbLow, sat.lnbHigh, port, 30) { msg ->
                    uiHandler.post {
                        tvLog.append("$msg\n")
                        sv.post { sv.fullScroll(View.FOCUS_DOWN) }
                    }
                }
                for (s in found) {
                    val key = "${sat.name}_${s.freq}_${s.sid}"
                    if (seen.add(key)) {
                        allFound.add(Channel(allFound.size + 1, s.name, s.freq, s.pol, s.sr, s.sid, s.tag, "", sat.name, port))
                    }
                }
            }
            uiHandler.post {
                if (allFound.isNotEmpty()) {
                    channels.clear()
                    channels.addAll(allFound)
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

    private fun exportSyncJsonString(): String {
        val arr = JSONArray()
        channels.forEach { c ->
            arr.put(JSONObject().apply {
                put("num", c.num); put("name", c.name); put("freq", c.freq)
                put("pol", c.pol); put("sr", c.sr); put("sid", c.sid)
                put("tag", c.tag); put("fav", c.fav); put("sat", c.sat); put("diseqc", c.diseqc)
            })
        }
        return JSONObject().apply {
            put("version", 1)
            put("source", "HazoTV-Android")
            put("channels", arr)
        }.toString(2)
    }

    private fun importSyncJsonString(raw: String): Int {
        val trimmed = raw.trim()
        val arr = if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed).getJSONArray("channels")
        if (arr.length() == 0) return 0
        val imported = mutableListOf<Channel>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            imported.add(Channel(
                o.optInt("num", i + 1),
                o.getString("name"),
                o.getInt("freq"),
                o.getString("pol"),
                o.getInt("sr"),
                o.getInt("sid"),
                o.optString("tag", "HD"),
                o.optString("fav", ""),
                o.optString("sat", "Türksat 4A/5B/6A"),
                o.optInt("diseqc", 0)
            ))
        }
        channels.clear()
        channels.addAll(imported)
        currentIdx = 0
        saveMemory()
        refreshVisibleList()
        adapter.notifyDataSetChanged()
        return imported.size
    }

    private fun getLocalIpAddress(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress ?: ""
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }

    private fun startSyncServer(): String {
        if (!syncServerRunning) {
            syncServerRunning = true
            Thread {
                try {
                    val ss = ServerSocket(18420)
                    syncServer = ss
                    while (syncServerRunning) {
                        val sock = ss.accept()
                        Thread {
                            try {
                                val body = exportSyncJsonString().toByteArray(Charsets.UTF_8)
                                val out = sock.getOutputStream()
                                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray(Charsets.US_ASCII))
                                out.write(body)
                                out.flush()
                            } catch (_: Exception) {
                            } finally {
                                try { sock.close() } catch (_: Exception) {}
                            }
                        }.start()
                    }
                } catch (_: Exception) {}
            }.start()
        }
        return "${getLocalIpAddress()}:18420"
    }

    private fun stopSyncServer() {
        syncServerRunning = false
        try { syncServer?.close() } catch (_: Exception) {}
        syncServer = null
    }

    private fun showSyncDialog() {
        val opts = arrayOf(
            "🌐 PC'den Wi-Fi ile Al (PC IP Gir)",
            "📡 Telefondan PC'ye Paylaş (Wi-Fi Sunucu)",
            "📤 Dosyaya Kaydet (HazoTV_Kanallar.json)",
            "📥 Dosyadan Yükle (HazoTV_Kanallar.json)",
            "📋 Listeyi Panoya Kopyala",
            "📋 Panodan Listeyi Yükle"
        )
        AlertDialog.Builder(this)
            .setTitle("🔄 PC ↔ Telefon Kanal Senkronizasyonu")
            .setItems(opts) { _, w ->
                when (w) {
                    0 -> {
                        val et = EditText(this).apply { hint = "PC IP (örn: 192.168.1.35)" }
                        AlertDialog.Builder(this)
                            .setTitle("PC IP Adresini Girin")
                            .setMessage("PC'deki Hazo TV uygulamasında 'Telefon Senkron' açıldığında görünen IP adresini yazın:")
                            .setView(et)
                            .setPositiveButton("Çek") { _, _ ->
                                val ip = et.text.toString().trim().removePrefix("http://").substringBefore(":")
                                if (ip.isEmpty()) return@setPositiveButton
                                Thread {
                                    try {
                                        val conn = URL("http://$ip:18420/channels.json").openConnection() as HttpURLConnection
                                        conn.connectTimeout = 4000
                                        conn.readTimeout = 5000
                                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                                        uiHandler.post {
                                            val n = importSyncJsonString(body)
                                            Toast.makeText(this, "PC'den $n kanal alındı!", Toast.LENGTH_LONG).show()
                                        }
                                    } catch (e: Exception) {
                                        uiHandler.post {
                                            Toast.makeText(this, "Bağlantı hatası: ${e.message}", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }.start()
                            }
                            .setNegativeButton("İptal", null)
                            .show()
                    }
                    1 -> {
                        val addr = startSyncServer()
                        AlertDialog.Builder(this)
                            .setTitle("📡 Telefon Paylaşımı Açık")
                            .setMessage("PC'deki Hazo TV -> Ayarlar -> Telefon Senkron bölümüne şu adresi yazın:\n\n$addr\n\n(Aynı Wi-Fi ağında olmalısınız)")
                            .setPositiveButton("Tamam", null)
                            .setNeutralButton("Durdur") { _, _ -> stopSyncServer() }
                            .show()
                    }
                    2 -> {
                        try {
                            val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                            val f = File(dir, "HazoTV_Kanallar.json")
                            f.writeText(exportSyncJsonString(), Charsets.UTF_8)
                            Toast.makeText(this, "Kaydedildi: ${f.absolutePath}", Toast.LENGTH_LONG).show()
                        } catch (e: Exception) {
                            Toast.makeText(this, "Kayıt hatası: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        try {
                            val dir = getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: filesDir
                            val f = File(dir, "HazoTV_Kanallar.json")
                            if (!f.exists()) {
                                Toast.makeText(this, "Dosya bulunamadı: ${f.name}", Toast.LENGTH_LONG).show()
                            } else {
                                val n = importSyncJsonString(f.readText(Charsets.UTF_8))
                                Toast.makeText(this, "$n kanal yüklendi!", Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Exception) {
                            Toast.makeText(this, "Okuma hatası: ${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    }
                    4 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("HazoTV Kanallar", exportSyncJsonString()))
                        Toast.makeText(this, "${channels.size} kanal panoya kopyalandı", Toast.LENGTH_SHORT).show()
                    }
                    5 -> {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                        try {
                            val n = importSyncJsonString(clip)
                            Toast.makeText(this, "Panodan $n kanal yüklendi!", Toast.LENGTH_SHORT).show()
                        } catch (_: Exception) {
                            Toast.makeText(this, "Panoda geçerli Hazo TV JSON listesi yok", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }


    private fun getChannelBrand(name: String): Pair<String, Int> {
        val n = normalizeTr(name)
        return when {
            n.contains("TRT 1") -> "TRT1" to Color.parseColor("#DC2626")
            n.contains("TRT HABER") -> "TRTH" to Color.parseColor("#0284C7")
            n.contains("TRT MUZIK") -> "TRTM" to Color.parseColor("#9333EA")
            n.contains("TRT COCUK") -> "TRTC" to Color.parseColor("#F59E0B")
            n.contains("TRT 4K") -> "4K" to Color.parseColor("#0F172A")
            n.contains("TRT") -> "TRT" to Color.parseColor("#E11D48")
            n.startsWith("ATV") -> "atv" to Color.parseColor("#EA580C")
            n.contains("A HABER") -> "aH" to Color.parseColor("#B91C1C")
            n.startsWith("A2") -> "a2" to Color.parseColor("#D97706")
            n.contains("KANAL D") -> "D" to Color.parseColor("#2563EB")
            n.contains("STAR") -> "★" to Color.parseColor("#BE123C")
            n.contains("SHOW MAX") -> "MAX" to Color.parseColor("#7C3AED")
            n.contains("SHOW") -> "SHOW" to Color.parseColor("#1E293B")
            n.startsWith("NOW") || n.contains("FOX") -> "NOW" to Color.parseColor("#E11D48")
            n.contains("KANAL 7") -> "7" to Color.parseColor("#1D4ED8")
            n.contains("TV8") || n.contains("TV 8") -> "tv8" to Color.parseColor("#4F46E5")
            n.contains("TGRT") -> "TGRT" to Color.parseColor("#0369A1")
            n.contains("CNN") -> "CNN" to Color.parseColor("#DC2626")
            n.contains("TV 2") || n.contains("TEVE") -> "tv2" to Color.parseColor("#0D9488")
            n.contains("ORDU") || n.contains("ALTAS") -> "OA" to Color.parseColor("#15803D")
            n.contains("360") -> "360" to Color.parseColor("#0F766E")
            n.contains("BEYAZ") -> "BYZ" to Color.parseColor("#334155")
            n.contains("TLC") -> "TLC" to Color.parseColor("#0284C7")
            n.contains("DMAX") -> "DMAX" to Color.parseColor("#1E293B")
            n.contains("CARTOON") -> "CN" to Color.parseColor("#111827")
            n.contains("MINIKA COCUK") -> "MC" to Color.parseColor("#EC4899")
            n.contains("MINIKA GO") -> "MGO" to Color.parseColor("#22C55E")
            n.contains("NTV") -> "NTV" to Color.parseColor("#059669")
            n.contains("HABERTURK") -> "HT" to Color.parseColor("#B91C1C")
            n.contains("HALK") -> "HALK" to Color.parseColor("#2563EB")
            n.contains("SOZCU") -> "SZC" to Color.parseColor("#DC2626")
            else -> {
                val words = n.split(" ").filter { it.isNotEmpty() && it != "HD" && it != "TV" }
                val abbr = if (words.size >= 2) "${words[0].first()}${words[1].first()}" else (words.firstOrNull()?.take(3) ?: "TV")
                val palette = intArrayOf(
                    Color.parseColor("#2563EB"), Color.parseColor("#0D9488"),
                    Color.parseColor("#D97706"), Color.parseColor("#7C3AED"),
                    Color.parseColor("#DB2777"), Color.parseColor("#059669")
                )
                abbr to palette[abs(n.hashCode()) % palette.size]
            }
        }
    }

    private fun getRealLogoUrls(chName: String): List<String> {
        val n = normalizeTr(chName)
        val slug = when {
            n.contains("TRT 1") -> "trt-1-tr.png"
            n.contains("TRT HABER") -> "trt-haber-tr.png"
            n.contains("TRT MUZIK") -> "trt-muzik-tr.png"
            n.contains("TRT COCUK") -> "trt-cocuk-tr.png"
            n.contains("TRT 4K") -> "trt-4k-tr.png"
            n.contains("TRT SPOR YILDIZ") -> "trt-spor-yildiz-tr.png"
            n.contains("TRT SPOR") -> "trt-spor-tr.png"
            n.contains("TRT BELGESEL") -> "trt-belgesel-tr.png"
            n.contains("TRT TURK") -> "trt-turk-tr.png"
            n.contains("TRT AVAZ") -> "trt-avaz-tr.png"
            n.contains("TRT KURDI") -> "trt-kurdi-tr.png"
            n.contains("TRT WORLD") -> "trt-world-tr.png"
            n.contains("KANAL 7") -> "kanal-7-tr.png"
            n.startsWith("NOW") || n.contains("FOX") -> "now-tr.png"
            n.contains("KANAL D") -> "kanal-d-tr.png"
            n.contains("STAR") -> "star-tv-tr.png"
            n.contains("SHOW MAX") -> "show-max-tr.png"
            n.contains("SHOW TURK") -> "show-turk-tr.png"
            n.contains("SHOW") -> "show-tv-tr.png"
            n.contains("ATV AVRUPA") -> "atv-avrupa-tr.png"
            n.startsWith("ATV") -> "atv-tr.png"
            n.contains("A HABER") -> "a-haber-tr.png"
            n.contains("A SPOR") -> "a-spor-tr.png"
            n.contains("A PARA") -> "a-para-tr.png"
            n.contains("A NEWS") -> "a-news-tr.png"
            n.startsWith("A2") -> "a2-tr.png"
            n.contains("TGRT HABER") -> "tgrt-haber-tr.png"
            n.contains("TGRT EU") -> "tgrt-eu-tr.png"
            n.contains("TGRT") -> "tgrt-belgesel-tr.png"
            n.contains("CNN") -> "cnn-turk-tr.png"
            n.contains("TV 2") || n.contains("TEVE") -> "teve2-tr.png"
            n.contains("360") -> "360-tr.png"
            n.contains("BEYAZ") -> "beyaz-tv-tr.png"
            n.contains("TLC") -> "tlc-tr.png"
            n.contains("DMAX") -> "dmax-tr.png"
            n.contains("CARTOON") -> "cartoon-network-tr.png"
            n.contains("MINIKA COCUK") -> "minika-cocuk-tr.png"
            n.contains("MINIKA GO") -> "minika-go-tr.png"
            n.contains("TV8 5") || n.contains("TV85") -> "tv8-5-tr.png"
            n.contains("TV8") || n.contains("TV 8") -> "tv8-tr.png"
            n.contains("NTV") -> "ntv-tr.png"
            n.contains("HABERTURK") -> "haberturk-tr.png"
            n.contains("HALK") -> "halk-tv-tr.png"
            n.contains("SOZCU") -> "sozcu-tv-tr.png"
            n.contains("BLOOMBERG") -> "bloomberg-ht-tr.png"
            n.contains("TELE 1") || n.contains("TELE1") -> "tele1-tr.png"
            n.contains("ULKE") -> "ulke-tv-tr.png"
            n.contains("24 TV") || n == "24" -> "24-tr.png"
            n.contains("HABER GLOBAL") -> "haber-global-tr.png"
            n.contains("DIYANET") -> "diyanet-tv-tr.png"
            else -> return emptyList()
        }
        val urls = mutableListOf(
            "https://raw.githubusercontent.com/GitLatte/m3ueditor/refs/heads/site/images/kanal-gorselleri/turkiye/$slug",
            "https://raw.githubusercontent.com/tv-logo/tv-logos/main/countries/turkey/$slug"
        )
        if (slug == "teve2-tr.png") urls.add("https://www.lyngsat.com/logo/tv/tt/teve_2_tr.png")
        if (slug == "trt-1-tr.png") urls.add("https://www.lyngsat.com/logo/tv/tt/trt-1-tr.png")
        return urls
    }

    private fun applyChannelLogo(tv: TextView, iv: ImageView, chName: String) {
        val (abbr, color) = getChannelBrand(chName)
        tv.text = abbr
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(5f).toFloat()
            setColor(color)
            setStroke(dp(1f), Color.parseColor("#AAFFFFFF"))
        }

        val urls = getRealLogoUrls(chName)
        if (urls.isEmpty()) {
            iv.tag = null
            iv.visibility = View.GONE
            tv.visibility = View.VISIBLE
            return
        }
        val key = urls.first().substringAfterLast("/")
        iv.tag = key

        val mem = logoCache.get(key)
        val darkLogoBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(5f).toFloat()
            setColor(Color.parseColor("#E60F172A"))
            setStroke(dp(1f), Color.parseColor("#88FFFFFF"))
        }
        if (mem != null) {
            iv.background = darkLogoBg
            iv.setImageBitmap(mem)
            iv.visibility = View.VISIBLE
            tv.visibility = View.INVISIBLE
            return
        }

        val diskFile = File(File(cacheDir, "picons"), key)
        if (diskFile.exists()) {
            val bmp = try { BitmapFactory.decodeFile(diskFile.absolutePath) } catch (_: Exception) { null }
            if (bmp != null) {
                logoCache.put(key, bmp)
                iv.background = darkLogoBg
                iv.setImageBitmap(bmp)
                iv.visibility = View.VISIBLE
                tv.visibility = View.INVISIBLE
                return
            }
        }

        iv.visibility = View.GONE
        tv.visibility = View.VISIBLE
        if (logoFailed.contains(key)) return
        synchronized(logoInFlight) {
            if (!logoInFlight.add(key)) return
        }
        logoExecutor.execute {
            var loaded: Bitmap? = null
            for (u in urls) {
                try {
                    val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 3500
                        readTimeout = 3500
                        setRequestProperty("User-Agent", "HazoTV-Android")
                    }
                    if (conn.responseCode == 200) {
                        val raw = conn.inputStream.use { it.readBytes() }
                        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                        if (bmp != null) {
                            val dir = File(cacheDir, "picons").apply { mkdirs() }
                            try { File(dir, key).writeBytes(raw) } catch (_: Exception) {}
                            loaded = bmp
                            conn.disconnect()
                            break
                        }
                    }
                    conn.disconnect()
                } catch (_: Exception) {}
            }
            synchronized(logoInFlight) { logoInFlight.remove(key) }
            if (loaded != null) {
                logoCache.put(key, loaded)
                uiHandler.post {
                    if (iv.tag == key) {
                        iv.background = darkLogoBg
                        iv.setImageBitmap(loaded)
                        iv.visibility = View.VISIBLE
                        tv.visibility = View.INVISIBLE
                    }
                }
            } else {
                logoFailed.add(key)
            }
        }
    }

    private fun showEpgReminderDialog() {
        val ch = channels.getOrNull(currentIdx) ?: return
        val (_, nextTitle) = driver.getEpgForSid(ch.sid)
        val nextStart = driver.getNextEpgStartMs(ch.sid)
        val opts = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()

        if (nextTitle.isNotEmpty() && nextStart > System.currentTimeMillis()) {
            val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nextStart))
            opts.add("📺 Sonraki: $nextTitle ($hm)")
            actions.add { addEpgReminder(ch, nextTitle, nextStart) }
        }
        for (min in intArrayOf(5, 10, 15, 30, 60)) {
            val lbl = if (nextTitle.isNotEmpty()) "$min dk sonra: $nextTitle" else "$min dk sonra: ${ch.name}"
            opts.add("⏱ $lbl")
            actions.add {
                val prog = if (nextTitle.isNotEmpty()) nextTitle else "${ch.name} Yayını"
                addEpgReminder(ch, prog, System.currentTimeMillis() + min * 60_000L)
            }
        }
        if (epgReminders.isNotEmpty()) {
            opts.add("🗑 Aktif Hatırlatıcıları Yönet (${epgReminders.size})")
            actions.add { manageEpgRemindersDialog() }
        }
        AlertDialog.Builder(this)
            .setTitle("⏰ EPG Program Hatırlatıcı — ${ch.name}")
            .setItems(opts.toTypedArray()) { _, w -> actions[w]() }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun addEpgReminder(ch: Channel, programTitle: String, triggerAtMs: Long) {
        epgReminders.removeAll { it.sid == ch.sid && it.programTitle == programTitle }
        epgReminders.add(EpgReminder(ch.sid, ch.name, programTitle, triggerAtMs))
        uiHandler.removeCallbacks(epgReminderRun)
        uiHandler.postDelayed(epgReminderRun, 10_000L)
        val hm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(triggerAtMs))
        Toast.makeText(this, "⏰ Hatırlatıcı kuruldu: $programTitle ($hm)", Toast.LENGTH_LONG).show()
    }

    private fun manageEpgRemindersDialog() {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val items = epgReminders.map { "${fmt.format(Date(it.triggerAtMs))} • ${it.channelName} — ${it.programTitle}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("⏰ Aktif Hatırlatıcılar (Silmek için dokun)")
            .setItems(items) { _, w ->
                epgReminders.removeAt(w)
                Toast.makeText(this, "Hatırlatıcı silindi", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    inner class ChannelAdapter : RecyclerView.Adapter<ChannelAdapter.VH>() {
        inner class VH(val row: LinearLayout, val logo: TextView, val logoIv: ImageView, val tv: TextView) : RecyclerView.ViewHolder(row)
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
            val logoW = if (deviceKind == DeviceKind.PHONE) dp(25f) else dp(34f)
            val logoH = if (deviceKind == DeviceKind.PHONE) dp(16f) else dp(22f)
            val logoSp = if (deviceKind == DeviceKind.PHONE) 7.5f else 9.5f
            val mPx = if (deviceKind == DeviceKind.PHONE) dp(2f) else dp(3f)
            val pH = if (deviceKind == DeviceKind.PHONE) dp(7f) else dp(10f)

            val logoBox = FrameLayout(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(logoW, logoH).apply {
                    marginEnd = dp(6f)
                }
            }
            val logo = TextView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                gravity = Gravity.CENTER
                maxLines = 1
                textSize = logoSp
                setTextColor(Color.WHITE)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            val logoIv = ImageView(parent.context).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(1f), dp(1f), dp(1f), dp(1f))
                visibility = View.GONE
            }
            logoBox.addView(logo)
            logoBox.addView(logoIv)
            val tv = TextView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                textSize = txtSp
                setTextColor(Color.parseColor("#0F172A"))
            }
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowH).apply {
                    setMargins(0, mPx, 0, mPx)
                }
                setPadding(pH, 0, pH, 0)
                background = makeGlassSelector()
                isFocusable = true
                isClickable = true
                addView(logoBox)
                addView(tv)
                setOnFocusChangeListener { _, hasFocus ->
                    tv.setTextColor(if (hasFocus) Color.WHITE else Color.parseColor("#0F172A"))
                }
            }
            return VH(row, logo, logoIv, tv)
        }
        override fun getItemCount() = visibleChannels.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val ch = visibleChannels[position]
            val active = (channels.getOrNull(currentIdx)?.sid == ch.sid && channels.getOrNull(currentIdx)?.num == ch.num)
            val favMark = if (ch.fav.isNotEmpty()) "★ " else ""
            applyChannelLogo(holder.logo, holder.logoIv, ch.name)
            holder.tv.text = "%s%s%04d  %s  [%s]".format(if (active) "▶ " else "", favMark, ch.num, ch.name, ch.tag)
            holder.row.setOnClickListener {
                val realIdx = channels.indexOfFirst { it.num == ch.num && it.sid == ch.sid }
                if (realIdx >= 0) tuneChannel(realIdx)
                closeChList()
            }
            holder.row.setOnLongClickListener {
                val realIdx = channels.indexOfFirst { it.num == ch.num && it.sid == ch.sid }
                if (realIdx >= 0) showChannelQuickActions(realIdx)
                true
            }
        }
    }
}
