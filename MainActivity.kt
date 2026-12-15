package com.hazotv.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    data class Channel(val num: Int, val name: String, val freq: Int, val pol: String, val sr: Int, val sid: Int, val tag: String)

    private val channels = listOf(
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
    private lateinit var driver: KankyUsbDriver
    private lateinit var usbManager: UsbManager
    private var player: ExoPlayer? = null
    private lateinit var infoBanner: LinearLayout
    private lateinit var chListPanel: LinearLayout
    private lateinit var tvChNum: TextView
    private lateinit var tvChName: TextView
    private lateinit var tvTpInfo: TextView
    private lateinit var tvSignal: TextView
    private lateinit var tvUsbStatus: TextView
    private lateinit var rvChannels: RecyclerView
    private lateinit var gestureDetector: GestureDetector
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideBannerRun = Runnable { infoBanner.visibility = View.GONE }

    private val ACTION_USB_PERM = "com.hazotv.app.USB_PERMISSION"
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_USB_PERM && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                val dev = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                if (dev != null) connectUsb(dev)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        infoBanner = findViewById(R.id.infoBanner)
        chListPanel = findViewById(R.id.chListPanel)
        tvChNum = findViewById(R.id.tvChNum)
        tvChName = findViewById(R.id.tvChName)
        tvTpInfo = findViewById(R.id.tvTpInfo)
        tvSignal = findViewById(R.id.tvSignal)
        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        rvChannels = findViewById(R.id.rvChannels)

        findViewById<Button>(R.id.btnCloseList).setOnClickListener { chListPanel.visibility = View.GONE }

        val prefs = getSharedPreferences("hazo_prefs", MODE_PRIVATE)
        currentIdx = prefs.getInt("last_idx", 0).coerceIn(0, channels.lastIndex)

        rvChannels.layoutManager = LinearLayoutManager(this)
        rvChannels.adapter = ChannelAdapter()

        player = ExoPlayer.Builder(this).build().also {
            findViewById<PlayerView>(R.id.playerView).apply {
                player = it
                useController = false
            }
        }

        // Android Phone Touch & Swipe Gestures
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleBanner()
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
        val filter = IntentFilter(ACTION_USB_PERM)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, filter)

        driver.findDevice(usbManager)?.let { dev ->
            if (usbManager.hasPermission(dev)) connectUsb(dev)
            else usbManager.requestPermission(dev, PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERM), PendingIntent.FLAG_IMMUTABLE))
        }
        showBannerBriefly()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return gestureDetector.onTouchEvent(event) || super.onTouchEvent(event)
    }

    // Android TV Box Remote Control (D-Pad, OK/Enter, Back, CH+/CH-)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val listOpen = chListPanel.visibility == View.VISIBLE
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                if (!listOpen) { stepChannel(1); return true }
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (!listOpen) { stepChannel(-1); return true }
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (!listOpen) { openChList(); return true }
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BACK -> {
                if (listOpen) { closeChList(); return true }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) { showBannerBriefly(); return true }
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!listOpen) { toggleBanner(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun connectUsb(dev: UsbDevice) {
        Thread {
            val ok = driver.open(usbManager, dev)
            uiHandler.post {
                if (ok) {
                    tvUsbStatus.text = "● Bağlandı (Kanky 4K)"
                    tvUsbStatus.setTextColor(Color.parseColor("#059669"))
                    driver.startUdpStream(12345)
                    tuneChannel(currentIdx)
                } else {
                    tvUsbStatus.text = "● USB Başlatılamadı"
                }
            }
        }.start()
    }

    private fun stepChannel(delta: Int) {
        val next = (currentIdx + delta + channels.size) % channels.size
        tuneChannel(next)
    }

    private fun tuneChannel(idx: Int) {
        currentIdx = idx
        getSharedPreferences("hazo_prefs", MODE_PRIVATE).edit().putInt("last_idx", idx).apply()
        val ch = channels[idx]
        tvChNum.text = "%04d".format(ch.num)
        tvChName.text = "${ch.name}  [${ch.tag}]"
        tvTpInfo.text = "Türksat 4A/5B/6A 42.0°E • ${ch.freq} MHz ${ch.pol} • SR ${ch.sr}"
        showBannerBriefly()

        if (driver.connected) {
            Thread {
                val st = driver.tuneTransponder(ch.freq, ch.pol, ch.sr)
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
        chListPanel.visibility = View.VISIBLE
        rvChannels.requestFocus()
    }

    private fun closeChList() {
        chListPanel.visibility = View.GONE
    }

    private fun toggleBanner() {
        if (infoBanner.visibility == View.VISIBLE) infoBanner.visibility = View.GONE
        else showBannerBriefly()
    }

    private fun showBannerBriefly() {
        infoBanner.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideBannerRun)
        uiHandler.postDelayed(hideBannerRun, 5000)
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
                setPadding(24, 22, 24, 22)
                textSize = 14f
                setTextColor(Color.parseColor("#1E293B"))
                isFocusable = true
                isClickable = true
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
