package com.hazotv.app

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

class KankyUsbDriver(private val context: Context) {

    companion object {
        const val VID = 0x23E2
        const val PID = 0x5270
        const val EP_TX_ADDR = 0x02
        const val EP_RX_ADDR = 0x81
        const val EP_TS_ADDR = 0x84
        const val I2C_BUS = 3
        const val AVL_ADDR = 0x28
        const val RDA_ADDR = 0x18

        const val AVL_REG_REPEATER = 0x11801C
        const val AVL_REG_HOST_CMD = 0x000200
        const val AVL_REG_SR_HZ = 0x000804
        const val AVL_REG_FEC_LOCK = 0x000408
        const val AVL_REG_DEMOD_LOCK = 0x00040A
        const val AVL_REG_SYNC_LOCK = 0x00040B
        const val AVL_REG_SNR_RAW = 0x000412

        const val TS_PACKET_SIZE = 188
        const val HTTP_PORT = 12346
    }

    data class SignalStatus(val locked: Boolean, val strengthPct: Int, val qualityPct: Int)
    data class ScannedChannel(
        val num: Int,
        val name: String,
        val freq: Int,
        val pol: String,
        val sr: Int,
        val sid: Int,
        val tag: String
    )

    private var conn: UsbDeviceConnection? = null
    private var epTx: UsbEndpoint? = null
    private var epRx: UsbEndpoint? = null
    private var epTs: UsbEndpoint? = null
    private var seq = 0xFF
    private val cmdLock = Any()
    private val rxBuf = ByteArray(512)
    private var cachedFwChunks: List<ByteArray>? = null
    private var cachedRegWrites: List<ByteArray>? = null
    private var cachedI2cWrites: List<Triple<Int, String, ByteArray>>? = null
    private val openLock = Any()

    @Volatile var connected = false
    @Volatile var demodReady = false
    @Volatile var streaming = false
    @Volatile var powerSaveMode = false
    @Volatile var isOpening = false
    var lastError: String = ""
    private var streamThread: Thread? = null
    private var sendThread: Thread? = null
    private var httpThread: Thread? = null
    private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var clientOut: OutputStream? = null
    private val outLock = Any()

    private var lastFreq = 0
    private var lastPol = ""
    private var lastSr = 0

    // SPTS Program Filter state
    @Volatile private var targetSid = 0
    @Volatile private var targetSetAtMs = 0L
    @Volatile private var targetPmtPid = -1
    @Volatile private var allowedPids = HashSet<Int>()
    @Volatile private var synthPatPkt: ByteArray? = null
    private var patCc = 0
    private val filterLock = Any()

    @Volatile var rawPacketCallback: ((ByteArray) -> Unit)? = null
    @Volatile var isRecording = false
    private var recOut: BufferedOutputStream? = null
    private val recLock = Any()
    private val eitNow = ConcurrentHashMap<Int, String>()
    private val eitNext = ConcurrentHashMap<Int, String>()
    private val eitNextStart = ConcurrentHashMap<Int, Long>()
    private val eitReader = EitReader(eitNow, eitNext, eitNextStart)

    fun getEpgForSid(sid: Int): Pair<String, String> {
        return Pair(eitNow[sid] ?: "", eitNext[sid] ?: "")
    }

    fun getNextEpgStartMs(sid: Int): Long = eitNextStart[sid] ?: 0L

    fun startRecording(file: File): Boolean {
        synchronized(recLock) {
            return try {
                recOut?.close()
                recOut = BufferedOutputStream(FileOutputStream(file), 65536)
                isRecording = true
                true
            } catch (_: Exception) {
                isRecording = false
                false
            }
        }
    }

    fun stopRecording() {
        synchronized(recLock) {
            isRecording = false
            try { recOut?.flush() } catch (_: Exception) {}
            try { recOut?.close() } catch (_: Exception) {}
            recOut = null
        }
    }

    fun setTargetSid(sid: Int) {
        synchronized(filterLock) {
            targetSid = sid
            targetSetAtMs = System.currentTimeMillis()
            targetPmtPid = -1
            allowedPids = HashSet()
            synthPatPkt = null
            patCc = 0
        }
    }

    fun findDevice(usbManager: UsbManager): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }
    }

    fun getDiagnostics(usbManager: UsbManager): String {
        val list = usbManager.deviceList.values
        val sb = StringBuilder()
        sb.append("Bağlı: $connected | Demod: $demodReady\n")
        sb.append("Durum: ${lastError.ifEmpty { "Bekleniyor" }}\n")
        sb.append("Aktif SID=$targetSid | PMT=0x${if (targetPmtPid > 0) targetPmtPid.toString(16) else "0"} | PID=${allowedPids.size}\n")
        sb.append("USB Cihaz Sayısı: ${list.size}\n")
        if (list.isEmpty()) {
            sb.append("Hiç USB OTG cihazı algılanmadı.\n")
            sb.append("• Telefon Ayarlarından 'OTG Bağlantısı'nı açın.\n")
            sb.append("• Harici beslemeli (Y-kablo/OTG hub) gerekebilir.")
        } else {
            for (d in list) {
                val hasPerm = usbManager.hasPermission(d)
                sb.append("• VID=0x${d.vendorId.toString(16).uppercase()} PID=0x${d.productId.toString(16).uppercase()} | İzin=$hasPerm | If=${d.interfaceCount}\n")
            }
        }
        return sb.toString().trim()
    }

    fun open(usbManager: UsbManager, device: UsbDevice): Boolean {
        synchronized(openLock) {
            if (connected && demodReady) return true
            isOpening = true
            try {
                lastError = ""
                try { conn?.close() } catch (_: Exception) {}
                conn = null
                connected = false
                demodReady = false
                lastFreq = 0

                val c = usbManager.openDevice(device)
                if (c == null) {
                    lastError = "openDevice null (USB OTG izni verilmedi)"
                    return false
                }
                epTx = null; epRx = null; epTs = null
                var claimed = 0
                for (i in 0 until device.interfaceCount) {
                    val intf = device.getInterface(i)
                    if (c.claimInterface(intf, true)) {
                        claimed++
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            try { c.setInterface(intf) } catch (_: Exception) {}
                        }
                    }
                    for (e in 0 until intf.endpointCount) {
                        val ep = intf.getEndpoint(e)
                        when (ep.address) {
                            EP_TX_ADDR -> epTx = ep
                            EP_RX_ADDR -> epRx = ep
                            EP_TS_ADDR -> epTs = ep
                        }
                    }
                }
                if (epTx == null || epRx == null || epTs == null) {
                    lastError = "Endpoint eksik (claimed=$claimed)"
                    c.close()
                    return false
                }
                conn = c
                connected = true
                seq = 0xFF
                return coldInit()
            } finally {
                isOpening = false
            }
        }
    }

    private fun it9300Checksum(body: ByteArray): Int {
        var s = 0
        var i = 0
        while (i < body.size - 1) {
            s += ((body[i].toInt() and 0xFF) shl 8) or (body[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (body.size % 2 == 1) {
            s += (body.last().toInt() and 0xFF) shl 8
        }
        return s.inv() and 0xFFFF
    }

    private fun it930xCmd(cmd: Int, payload: ByteArray, timeoutMs: Int = 2000): ByteArray {
        val c = conn ?: throw IllegalStateException("USB kapalı")
        val tx = epTx ?: throw IllegalStateException("EP_TX yok")
        val rx = epRx ?: throw IllegalStateException("EP_RX yok")
        synchronized(cmdLock) {
            var lastEx: Exception? = null
            for (attempt in 0 until 2) {
                try {
                    seq = (seq + 1) and 0xFF
                    val body = ByteArray(3 + payload.size)
                    body[0] = 0x00
                    body[1] = cmd.toByte()
                    body[2] = seq.toByte()
                    System.arraycopy(payload, 0, body, 3, payload.size)

                    val csum = it9300Checksum(body)
                    val frame = ByteArray(1 + body.size + 2)
                    frame[0] = (body.size + 2).toByte()
                    System.arraycopy(body, 0, frame, 1, body.size)
                    frame[frame.size - 2] = ((csum shr 8) and 0xFF).toByte()
                    frame[frame.size - 1] = (csum and 0xFF).toByte()

                    val wr = c.bulkTransfer(tx, frame, frame.size, timeoutMs)
                    if (wr < 0) throw IllegalStateException("bulk write hata ($wr) cmd=0x${cmd.toString(16)}")

                    val rd = c.bulkTransfer(rx, rxBuf, rxBuf.size, timeoutMs)
                    if (rd < 5) throw IllegalStateException("kısa yanıt ($rd bayt) cmd=0x${cmd.toString(16)}")
                    if (rxBuf[2].toInt() != 0) throw IllegalStateException("IT9300 durum=0x${rxBuf[2].toInt() and 0xFF}")
                    return rxBuf.copyOfRange(3, rd - 2)
                } catch (e: Exception) {
                    lastEx = e
                    Thread.sleep(15)
                }
            }
            throw lastEx ?: IllegalStateException("USB komut hatası")
        }
    }

    private fun i2cWrite(addr: Int, data: ByteArray) {
        val payload = ByteArray(3 + data.size)
        payload[0] = data.size.toByte()
        payload[1] = I2C_BUS.toByte()
        payload[2] = addr.toByte()
        System.arraycopy(data, 0, payload, 3, data.size)
        it930xCmd(0x2B, payload)
    }

    private fun i2cRead(addr: Int, len: Int): ByteArray {
        return it930xCmd(0x2A, byteArrayOf(len.toByte(), I2C_BUS.toByte(), addr.toByte()))
    }

    private fun hexToBytes(hex: String): ByteArray {
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun ensureInitCache() {
        if (cachedFwChunks != null && cachedRegWrites != null && cachedI2cWrites != null) return
        val jsonStr = context.assets.open("kanky_cold_init.json").bufferedReader().use { it.readText() }
        val root = JSONObject(jsonStr)
        val fw = root.getJSONArray("it9300_fw_chunks")
        cachedFwChunks = List(fw.length()) { hexToBytes(fw.getString(it)) }
        val regs = root.getJSONArray("it9300_reg_writes")
        cachedRegWrites = List(regs.length()) { hexToBytes(regs.getString(it)) }
        val i2c = root.getJSONArray("avl_rda_i2c_writes")
        cachedI2cWrites = List(i2c.length()) {
            val arr = i2c.getJSONArray(it)
            val addr = arr.getInt(0)
            val hex = arr.getString(1)
            Triple(addr, hex, hexToBytes(hex))
        }
    }

    private fun coldInit(): Boolean {
        return try {
            val fwInfo = try { it930xCmd(0x22, byteArrayOf(0x01), 600) } catch (_: Exception) { ByteArray(0) }
            val needsFw = fwInfo.size < 4 || fwInfo.all { it.toInt() == 0 }

            // Fast warm-boot check: if IT9300 FW & AVL62X1 are already awake, skip full upload
            if (!needsFw) {
                val avlAwake = try {
                    i2cWrite(AVL_ADDR, byteArrayOf(0x00, 0x02, 0x00))
                    val st = i2cRead(AVL_ADDR, 2)
                    st.size >= 2 && (st[0].toInt() == 0 && st[1].toInt() == 0)
                } catch (_: Exception) { false }
                if (avlAwake) {
                    demodReady = true
                    lastError = "Hazır"
                    return true
                }
            }

            ensureInitCache()
            if (needsFw) {
                for (chunk in cachedFwChunks!!) {
                    it930xCmd(0x29, chunk, 1800)
                }
                it930xCmd(0x23, byteArrayOf(), 1800)
                Thread.sleep(20)
            }

            for (reg in cachedRegWrites!!) {
                it930xCmd(0x01, reg, 1200)
            }
            Thread.sleep(20)

            for ((addr, hex, bytes) in cachedI2cWrites!!) {
                i2cWrite(addr, bytes)
                if (addr == AVL_ADDR) {
                    if (hex == "0002000018") waitAvlReady(1200)
                    else if (hex == "0002000001") waitAvlReady(600)
                    else if (hex == "11005000200000") Thread.sleep(8)
                }
            }
            demodReady = true
            lastError = "Hazır"
            true
        } catch (e: Exception) {
            demodReady = false
            lastError = e.message ?: e.toString()
            false
        }
    }

    private fun avlWriteU32(reg: Int, valU32: Int) {
        val b = ByteBuffer.allocate(7).order(ByteOrder.BIG_ENDIAN)
        b.put((reg shr 16).toByte()); b.put((reg shr 8).toByte()); b.put(reg.toByte())
        b.putInt(valU32)
        i2cWrite(AVL_ADDR, b.array())
    }

    private fun avlWriteU16(reg: Int, valU16: Int) {
        val b = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
        b.put((reg shr 16).toByte()); b.put((reg shr 8).toByte()); b.put(reg.toByte())
        b.putShort(valU16.toShort())
        i2cWrite(AVL_ADDR, b.array())
    }

    private fun avlWriteBytes(reg: Int, data: ByteArray) {
        val b = ByteArray(3 + data.size)
        b[0] = (reg shr 16).toByte(); b[1] = (reg shr 8).toByte(); b[2] = reg.toByte()
        System.arraycopy(data, 0, b, 3, data.size)
        i2cWrite(AVL_ADDR, b)
    }

    private fun avlReadBytes(reg: Int, len: Int): ByteArray {
        i2cWrite(AVL_ADDR, byteArrayOf((reg shr 16).toByte(), (reg shr 8).toByte(), reg.toByte()))
        return i2cRead(AVL_ADDR, len)
    }

    private fun waitAvlReady(timeoutMs: Long = 800L) {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            val r = avlReadBytes(AVL_REG_HOST_CMD, 2)
            if (r.size >= 2 && r[0].toInt() == 0 && r[1].toInt() == 0) return
            Thread.sleep(20)
        }
    }

    private fun tuneRda5815m(ifFreqMhz: Int, srKsps: Int) {
        repeat(3) { avlWriteU32(AVL_REG_REPEATER, 0x00000007) }
        val ifMhz = ifFreqMhz.coerceIn(250, 2300)
        val fw = ifMhz.toLong() * 0x12F68L
        val bw = if (srKsps <= 3999) 0x44 else (0x40 or min(0x28, srKsps / 1000))

        i2cWrite(RDA_ADDR, byteArrayOf(0x04, 0xE1.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x2B, 0x95.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x07, ((fw shr 24) and 0xFF).toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x08, ((fw shr 16) and 0xFF).toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x09, ((fw shr 8) and 0xFF).toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x0A, (fw and 0xFF).toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x0B, bw.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x04, 0xE3.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x2B, 0x97.toByte()))
        Thread.sleep(5)
        repeat(3) { avlWriteU32(AVL_REG_REPEATER, 0x00000006) }
    }

    private fun set22kHzTone(enable: Boolean) {
        var ctrl = ByteBuffer.wrap(avlReadBytes(0x16C000, 4)).order(ByteOrder.BIG_ENDIAN).int
        if (enable) {
            ctrl = (ctrl and 0xFFFFFFF8.toInt()) or 0x03
            avlWriteU32(0x16C000, ctrl)
            ctrl = ctrl or (1 shl 10)
        } else {
            ctrl = ctrl and 0xFFFFF3FF.toInt()
        }
        avlWriteU32(0x16C000, ctrl)
    }

    private fun sendDiseqc10(portIdx: Int, horizontal: Boolean, highBand: Boolean) {
        val nibble = ((portIdx and 0x03) shl 2) or (if (horizontal) 0x02 else 0x00) or (if (highBand) 0x01 else 0x00)
        val msg = byteArrayOf(0xE0.toByte(), 0x10, 0x38, (0xF0 or nibble).toByte())
        set22kHzTone(false)
        Thread.sleep(15)
        var ctrl = ByteBuffer.wrap(avlReadBytes(0x16C000, 4)).order(ByteOrder.BIG_ENDIAN).int
        ctrl = (ctrl and 0xFFFFF3F8.toInt()) or (1 shl 3)
        avlWriteU32(0x16C000, ctrl)
        for (b in msg) {
            avlWriteU32(0x16C080, b.toInt() and 0xFF)
        }
        avlWriteU32(0x16C000, (ctrl and 0xFFFFFF00.toInt()) or 0x08 or ((msg.size - 1) shl 4) or 0x04)
        Thread.sleep(60)
    }

    fun tuneTransponder(freqMhz: Int, pol: String, srKsps: Int, lnbLow: Int = 9750, lnbHigh: Int = 10600, diseqcPort: Int = 0): SignalStatus {
        synchronized(openLock) {
            if (!connected || !demodReady) return SignalStatus(false, 0, 0)
            if (freqMhz == lastFreq && pol.equals(lastPol, true) && srKsps == lastSr) {
                return SignalStatus(true, 85, 80)
            }
            val highBand = freqMhz >= 11700
            val lo = if (highBand) lnbHigh else lnbLow
            val ifMhz = abs(freqMhz - lo)
            val isH = pol.uppercase() == "H"

            try {
                tuneRda5815m(ifMhz, srKsps)

                avlWriteU32(0x12000C, 0x00000000)
                avlWriteU32(0x120008, 0x00000000)
                avlWriteU32(0x12000C, 0x00000001)
                avlWriteU32(0x120008, if (isH) 0x00000001 else 0x00000000)

                if (diseqcPort > 0) sendDiseqc10(diseqcPort - 1, isH, highBand)
                set22kHzTone(highBand)
                Thread.sleep(40)

                waitAvlReady()
                avlWriteU16(AVL_REG_HOST_CMD, 0x0003)
                waitAvlReady()

                avlWriteBytes(0x000851, byteArrayOf(0x00))
                avlWriteBytes(0x000852, byteArrayOf(0x01))
                avlWriteU32(AVL_REG_SR_HZ, srKsps * 1000)
                avlWriteU32(0x000830, 0x00000000)
                avlWriteU32(0x00085C, 0x00800000)
                avlWriteBytes(0xA00605, byteArrayOf(0xFF.toByte()))
                avlWriteBytes(0xA0060A, byteArrayOf(0x00))
                avlWriteBytes(0xA00604, byteArrayOf(0x00))

                waitAvlReady()
                avlWriteU16(AVL_REG_HOST_CMD, 0x0002)
                waitAvlReady()

                repeat(35) {
                    Thread.sleep(25)
                    val st = getSignalStatus()
                    if (st.locked) {
                        lastFreq = freqMhz
                        lastPol = pol
                        lastSr = srKsps
                        return st
                    }
                }
            } catch (e: Exception) {
                lastError = e.message ?: e.toString()
            }
            return getSignalStatus()
        }
    }

    fun getSignalStatus(): SignalStatus {
        if (!connected || !demodReady) return SignalStatus(false, 0, 0)
        return try {
            val fec = avlReadBytes(AVL_REG_FEC_LOCK, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val demod = avlReadBytes(AVL_REG_DEMOD_LOCK, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val sync = avlReadBytes(AVL_REG_SYNC_LOCK, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val snrBytes = avlReadBytes(AVL_REG_SNR_RAW, 2)
            val snrRaw = if (snrBytes.size >= 2) ByteBuffer.wrap(snrBytes).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF else 0
            val locked = (fec == 1 && demod == 1 && sync == 1)
            val snrDb = snrRaw / 100.0
            val q = if (locked) min(100, ((snrDb / 18.0) * 100).toInt().coerceAtLeast(10)) else 0
            SignalStatus(locked, if (locked) 85 else 20, q)
        } catch (_: Exception) {
            SignalStatus(false, 0, 0)
        }
    }

    fun stopStreamServer() {
        streaming = false
        rawPacketCallback = null
        synchronized(outLock) {
            try { clientOut?.close() } catch (_: Exception) {}
            try { clientSocket?.close() } catch (_: Exception) {}
            clientOut = null; clientSocket = null
        }
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    fun startStreamServer() {
        if (streaming || !connected) return
        streaming = true
        val bufSize = 32768
        val poolCount = 12
        val freePool = ArrayBlockingQueue<ByteArray>(poolCount)
        repeat(poolCount) { freePool.offer(ByteArray(bufSize)) }
        val queue = ArrayBlockingQueue<Pair<ByteArray, Int>>(poolCount)

        // 1. Local HTTP MPEG-TS Server (zero packet loss over TCP loopback for ExoPlayer)
        httpThread = Thread {
            try {
                val ss = ServerSocket(HTTP_PORT, 4, InetAddress.getByName("127.0.0.1"))
                ss.reuseAddress = true
                serverSocket = ss
                while (streaming) {
                    val sock = try { ss.accept() } catch (_: Exception) { break }
                    sock.tcpNoDelay = true
                    sock.sendBufferSize = 512 * 1024
                    try {
                        val ins = sock.getInputStream()
                        val hdrBuf = ByteArray(1024)
                        ins.read(hdrBuf) // consume HTTP GET
                        val out = BufferedOutputStream(sock.getOutputStream(), 32768)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        synchronized(outLock) {
                            try { clientOut?.close() } catch (_: Exception) {}
                            try { clientSocket?.close() } catch (_: Exception) {}
                            clientSocket = sock
                            clientOut = out
                        }
                    } catch (_: Exception) {
                        try { sock.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }

        // 2. USB Producer Thread: Zero-allocation async UsbRequest pipeline
        streamThread = Thread {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}
            val c = conn ?: return@Thread
            val ep = epTs ?: return@Thread

            val reqCount = 4
            val reqs = Array(reqCount) { UsbRequest().apply { initialize(c, ep) } }
            val bufs = Array(reqCount) { ByteBuffer.allocateDirect(bufSize) }
            var useAsync = true
            try {
                for (i in 0 until reqCount) {
                    bufs[i].clear()
                    if (!reqs[i].queue(bufs[i])) {
                        useAsync = false
                        break
                    }
                }
            } catch (_: Exception) {
                useAsync = false
            }

            if (useAsync) {
                while (streaming) {
                    val req = try { c.requestWait() } catch (_: Exception) { null } ?: break
                    val idx = reqs.indexOf(req)
                    if (idx >= 0) {
                        val b = bufs[idx]
                        b.flip()
                        val n = b.remaining()
                        if (n > 0) {
                            val pooled = freePool.poll() ?: ByteArray(bufSize)
                            val copyLen = min(n, pooled.size)
                            b.get(pooled, 0, copyLen)
                            if (!queue.offer(pooled to copyLen)) {
                                freePool.offer(pooled)
                            }
                        }
                        if (streaming) {
                            b.clear()
                            req.queue(b)
                        }
                    }
                }
                for (r in reqs) {
                    try { r.cancel() } catch (_: Exception) {}
                    try { r.close() } catch (_: Exception) {}
                }
            } else {
                val raw = ByteArray(bufSize)
                while (streaming) {
                    val n = c.bulkTransfer(ep, raw, raw.size, 300)
                    if (n > 0) {
                        val pooled = freePool.poll() ?: ByteArray(bufSize)
                        val copyLen = min(n, pooled.size)
                        System.arraycopy(raw, 0, pooled, 0, copyLen)
                        if (!queue.offer(pooled to copyLen)) freePool.offer(pooled)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        // 3. TS Demux & SPTS Filter Consumer Thread
        sendThread = Thread {
            try {
                Process.setThreadPriority(if (powerSaveMode) Process.THREAD_PRIORITY_DEFAULT else Process.THREAD_PRIORITY_DISPLAY)
            } catch (_: Exception) {}
            val acc = ByteArray(262144)
            var accLen = 0
            val outBatch = ByteArray(TS_PACKET_SIZE * (if (powerSaveMode) 32 else 24))
            var outLen = 0
            var pktBuf: ByteArray? = null

            while (streaming) {
                val item = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val chunk = item.first
                val chunkLen = item.second
                if (accLen + chunkLen > acc.size) accLen = 0
                System.arraycopy(chunk, 0, acc, accLen, chunkLen)
                accLen += chunkLen
                freePool.offer(chunk)

                var pos = 0
                val cb = rawPacketCallback
                val parseEit = !powerSaveMode
                while (pos + TS_PACKET_SIZE <= accLen) {
                    if (acc[pos].toInt() != 0x47) {
                        pos++
                        continue
                    }
                    if (cb != null) {
                        val p = pktBuf ?: ByteArray(TS_PACKET_SIZE).also { pktBuf = it }
                        System.arraycopy(acc, pos, p, 0, TS_PACKET_SIZE)
                        cb(p)
                    }

                    val pid = ((acc[pos + 1].toInt() and 0x1F) shl 8) or (acc[pos + 2].toInt() and 0xFF)
                    if (parseEit && pid == 0x0012 && (acc[pos + 1].toInt() and 0x40) != 0) {
                        eitReader.feedPacket(acc, pos)
                    }
                    val pktToSend = filterPacket(acc, pos, pid)
                    if (pktToSend != null) {
                        System.arraycopy(pktToSend, 0, outBatch, outLen, TS_PACKET_SIZE)
                        outLen += TS_PACKET_SIZE
                        if (outLen >= outBatch.size) {
                            flushToHttp(outBatch, outLen)
                            outLen = 0
                        }
                    }
                    pos += TS_PACKET_SIZE
                }
                if (outLen > 0) {
                    flushToHttp(outBatch, outLen)
                    outLen = 0
                }
                val rem = accLen - pos
                if (rem > 0 && pos > 0) System.arraycopy(acc, pos, acc, 0, rem)
                accLen = rem
            }
        }.apply { isDaemon = true; start() }
    }

    private fun flushToHttp(data: ByteArray, len: Int) {
        if (isRecording) {
            synchronized(recLock) {
                try { recOut?.write(data, 0, len) } catch (_: Exception) {}
            }
        }
        synchronized(outLock) {
            val out = clientOut ?: return
            try {
                out.write(data, 0, len)
                out.flush()
            } catch (_: Exception) {
                try { clientOut?.close() } catch (_: Exception) {}
                try { clientSocket?.close() } catch (_: Exception) {}
                clientOut = null
                clientSocket = null
            }
        }
    }

    private fun filterPacket(acc: ByteArray, pos: Int, pid: Int): ByteArray? {
        synchronized(filterLock) {
            val sid = targetSid
            if (sid <= 0) {
                val copy = ByteArray(TS_PACKET_SIZE)
                System.arraycopy(acc, pos, copy, 0, TS_PACKET_SIZE)
                return copy
            }
            if (pid == 0x0000) {
                if ((acc[pos + 1].toInt() and 0x40) != 0) {
                    parsePatAndSynth(acc, pos, sid)
                }
                val sp = synthPatPkt ?: return null
                patCc = (patCc + 1) and 0x0F
                sp[3] = (0x10 or patCc).toByte()
                return sp
            }
            if (pid == targetPmtPid) {
                if ((acc[pos + 1].toInt() and 0x40) != 0) {
                    parsePmt(acc, pos)
                }
                val copy = ByteArray(TS_PACKET_SIZE)
                System.arraycopy(acc, pos, copy, 0, TS_PACKET_SIZE)
                return copy
            }
            if (allowedPids.contains(pid)) {
                val copy = ByteArray(TS_PACKET_SIZE)
                System.arraycopy(acc, pos, copy, 0, TS_PACKET_SIZE)
                return copy
            }
            return null
        }
    }

    private fun parsePatAndSynth(acc: ByteArray, pos: Int, wantedSid: Int) {
        val afc = (acc[pos + 3].toInt() shr 4) and 3
        var p = pos + 4
        if (afc == 3) p += 1 + (acc[pos + 4].toInt() and 0xFF)
        if (p >= pos + TS_PACKET_SIZE - 1) return
        val ptr = acc[p].toInt() and 0xFF
        val s = p + 1 + ptr
        if (s + 8 >= pos + TS_PACKET_SIZE || (acc[s].toInt() and 0xFF) != 0x00) return
        val slen = 3 + (((acc[s + 1].toInt() and 0x0F) shl 8) or (acc[s + 2].toInt() and 0xFF))
        val end = min(pos + TS_PACKET_SIZE, s + slen - 4)
        var i = s + 8
        var firstSid = 0
        var firstPmt = -1
        var matchedPmt = -1
        while (i + 4 <= end) {
            val prog = ((acc[i].toInt() and 0xFF) shl 8) or (acc[i + 1].toInt() and 0xFF)
            val pmt = ((acc[i + 2].toInt() and 0x1F) shl 8) or (acc[i + 3].toInt() and 0xFF)
            if (prog > 0) {
                if (firstPmt < 0) { firstSid = prog; firstPmt = pmt }
                if (prog == wantedSid) { matchedPmt = pmt; break }
            }
            i += 4
        }
        val finalSid = if (matchedPmt > 0) wantedSid else if (System.currentTimeMillis() - targetSetAtMs > 2500L && firstPmt > 0) firstSid else return
        val finalPmt = if (matchedPmt > 0) matchedPmt else firstPmt
        if (targetPmtPid != finalPmt || synthPatPkt == null) {
            targetPmtPid = finalPmt
            synthPatPkt = buildSinglePat(finalSid, finalPmt)
        }
    }

    private fun parsePmt(acc: ByteArray, pos: Int) {
        val afc = (acc[pos + 3].toInt() shr 4) and 3
        var p = pos + 4
        if (afc == 3) p += 1 + (acc[pos + 4].toInt() and 0xFF)
        if (p >= pos + TS_PACKET_SIZE - 1) return
        val ptr = acc[p].toInt() and 0xFF
        val s = p + 1 + ptr
        if (s + 12 >= pos + TS_PACKET_SIZE || (acc[s].toInt() and 0xFF) != 0x02) return
        val slen = 3 + (((acc[s + 1].toInt() and 0x0F) shl 8) or (acc[s + 2].toInt() and 0xFF))
        val end = min(pos + TS_PACKET_SIZE, s + slen - 4)
        val pcrPid = ((acc[s + 8].toInt() and 0x1F) shl 8) or (acc[s + 9].toInt() and 0xFF)
        val progInfoLen = ((acc[s + 10].toInt() and 0x0F) shl 8) or (acc[s + 11].toInt() and 0xFF)
        val nextSet = HashSet<Int>()
        if (pcrPid in 1..0x1FFE) nextSet.add(pcrPid)
        var i = s + 12 + progInfoLen
        while (i + 5 <= end) {
            val esPid = ((acc[i + 1].toInt() and 0x1F) shl 8) or (acc[i + 2].toInt() and 0xFF)
            val esInfoLen = ((acc[i + 3].toInt() and 0x0F) shl 8) or (acc[i + 4].toInt() and 0xFF)
            if (esPid in 1..0x1FFE) nextSet.add(esPid)
            i += 5 + esInfoLen
        }
        if (nextSet.isNotEmpty()) allowedPids = nextSet
    }

    private fun buildSinglePat(sid: Int, pmtPid: Int): ByteArray {
        val pkt = ByteArray(TS_PACKET_SIZE) { 0xFF.toByte() }
        pkt[0] = 0x47; pkt[1] = 0x40; pkt[2] = 0x00; pkt[3] = 0x10; pkt[4] = 0x00
        val sec = ByteArray(16)
        sec[0] = 0x00; sec[1] = 0xB0.toByte(); sec[2] = 13
        sec[3] = 0x00; sec[4] = 0x01; sec[5] = 0xC1.toByte(); sec[6] = 0x00; sec[7] = 0x00
        sec[8] = ((sid shr 8) and 0xFF).toByte(); sec[9] = (sid and 0xFF).toByte()
        sec[10] = (0xE0 or ((pmtPid shr 8) and 0x1F)).toByte(); sec[11] = (pmtPid and 0xFF).toByte()
        val crc = mpegCrc32(sec, 0, 12)
        sec[12] = ((crc shr 24) and 0xFF).toByte()
        sec[13] = ((crc shr 16) and 0xFF).toByte()
        sec[14] = ((crc shr 8) and 0xFF).toByte()
        sec[15] = (crc and 0xFF).toByte()
        System.arraycopy(sec, 0, pkt, 5, 16)
        return pkt
    }

    private fun mpegCrc32(data: ByteArray, off: Int, len: Int): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (i in off until off + len) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and 0x80000000.toInt()) != 0) (crc shl 1) xor 0x04C11DB7 else (crc shl 1)
            }
        }
        return crc
    }

    fun runTkgsUpdate(lnbLow: Int, lnbHigh: Int, diseqcPort: Int, onLog: (String) -> Unit): List<ScannedChannel> {
        if (!connected || !demodReady) {
            onLog("HATA: Kanky Link 4K USB cihazı bağlı değil.")
            return emptyList()
        }
        val locs = mutableListOf<Triple<Int, String, Int>>()
        val pids = mutableListOf<Int>()
        try {
            val conf = JSONObject(context.assets.open("tkgs_conf.json").bufferedReader().use { it.readText() })
            val arr = conf.getJSONArray("locations")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                locs.add(Triple(o.getInt("freq"), o.getString("pol").uppercase(), o.getInt("sr")))
                pids.add(o.optInt("pid", 8181))
            }
        } catch (_: Exception) {
            locs.add(Triple(12380, "V", 27500)); pids.add(8181)
        }

        if (!streaming) startStreamServer()
        for (i in locs.indices) {
            val (freq, pol, sr) = locs[i]
            val pid = pids[i]
            onLog("[${i + 1}/${locs.size}] TKGS TP deneniyor: $freq MHz $pol SR=$sr (PID $pid)...")
            val st = tuneTransponder(freq, pol, sr, lnbLow, lnbHigh, diseqcPort)
            if (!st.locked) {
                onLog("  -> Kilitlenemedi (Sinyal %${st.strengthPct}), sonraki TP...")
                continue
            }
            onLog("  -> Kilitlendi! (Kalite %${st.qualityPct}) Tablo okunuyor...")
            val reader = Tkgs0xA7Reader(pid)
            val sdt = SdtReader(freq, pol, sr)
            rawPacketCallback = { pkt ->
                reader.feedPacket(pkt)
                sdt.feedPacket(pkt)
            }
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 5500L) {
                if (reader.isComplete() && System.currentTimeMillis() - t0 > 1500L) break
                Thread.sleep(150)
            }
            rawPacketCallback = null
            val list = reader.finish()
            if (list.isNotEmpty()) {
                onLog("TKGS başarılı! ${list.size} TV kanalı alındı.")
                return list
            }
            val fallback = sdt.finish()
            if (fallback.isNotEmpty()) {
                onLog("SDT yedek: ${fallback.size} kanal alındı.")
                return fallback
            }
        }
        onLog("TKGS tablosu alınamadı (anten/sinyal kontrol edin).")
        return emptyList()
    }

    data class SatelliteDef(val name: String, val lnbLow: Int, val lnbHigh: Int, val tps: List<Triple<Int, String, Int>>)

    fun loadSatellites(): List<SatelliteDef> {
        val result = mutableListOf<SatelliteDef>()
        try {
            val raw = context.assets.open("satellites.json").bufferedReader().use { it.readText() }
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name", "Uydu ${i + 1}")
                val lnbParts = o.optString("lnb", "9750,10600").split(",")
                val low = lnbParts.getOrNull(0)?.trim()?.toIntOrNull() ?: 9750
                val high = lnbParts.getOrNull(1)?.trim()?.toIntOrNull() ?: 10600
                val tpsArr = o.optJSONArray("tps")
                val tps = mutableListOf<Triple<Int, String, Int>>()
                if (tpsArr != null) {
                    for (j in 0 until tpsArr.length()) {
                        val tp = tpsArr.getJSONObject(j)
                        val f = tp.optInt("freq", 0)
                        val p = tp.optString("pol", "V").uppercase()
                        val sr = tp.optInt("sr", 27500)
                        if (f > 0) tps.add(Triple(f, p, sr))
                    }
                }
                if (tps.isNotEmpty()) result.add(SatelliteDef(name, low, high, tps))
            }
        } catch (_: Exception) {}
        return result
    }

    fun scanSatellite(
        satName: String,
        tpsInput: List<Triple<Int, String, Int>>,
        lnbLow: Int,
        lnbHigh: Int,
        diseqcPort: Int,
        maxTps: Int = 35,
        onLog: (String) -> Unit
    ): List<ScannedChannel> {
        if (!connected || !demodReady) {
            onLog("HATA: USB cihazı bağlı değil.")
            return emptyList()
        }
        if (!streaming) startStreamServer()
        val tps = tpsInput.take(maxTps)
        val out = mutableListOf<ScannedChannel>()
        val seen = HashSet<String>()
        onLog("Uydu: $satName (DiSEqC=${if (diseqcPort == 0) "Kapalı" else "Port $diseqcPort"}, ${tps.size} TP)")
        for (i in tps.indices) {
            val (f, p, sr) = tps[i]
            onLog("[${i + 1}/${tps.size}] Taranıyor: $f MHz $p SR=$sr...")
            val st = tuneTransponder(f, p, sr, lnbLow, lnbHigh, diseqcPort)
            if (!st.locked) continue
            val sdt = SdtReader(f, p, sr)
            rawPacketCallback = { pkt -> sdt.feedPacket(pkt) }
            Thread.sleep(1600)
            rawPacketCallback = null
            val found = sdt.finish()
            for (ch in found) {
                val key = "${ch.freq}_${ch.sid}"
                if (seen.add(key)) out.add(ch.copy(num = out.size + 1))
            }
            onLog("  -> ${found.size} kanal (Toplam: ${out.size})")
        }
        return out
    }

    fun scanTurksatSample(lnbLow: Int, lnbHigh: Int, diseqcPort: Int, onLog: (String) -> Unit): List<ScannedChannel> {
        val sats = loadSatellites()
        val turksat = sats.firstOrNull { it.name.contains("Türksat", true) || it.name.contains("Turksat", true) }
        val tps = turksat?.tps ?: listOf(
            Triple(11958, "V", 27500),
            Triple(12053, "H", 27500),
            Triple(12380, "V", 27500)
        )
        return scanSatellite(turksat?.name ?: "Türksat 4A/5B/6A", tps, lnbLow, lnbHigh, diseqcPort, 25, onLog)
    }

    fun close() {
        stopRecording()
        streaming = false
        connected = false
        demodReady = false
        rawPacketCallback = null
        synchronized(outLock) {
            try { clientOut?.close() } catch (_: Exception) {}
            try { clientSocket?.close() } catch (_: Exception) {}
            clientOut = null; clientSocket = null
        }
        try { serverSocket?.close() } catch (_: Exception) {}
        try { conn?.close() } catch (_: Exception) {}
        conn = null
    }

    private class SdtReader(val freq: Int, val pol: String, val sr: Int) {
        private val map = LinkedHashMap<Int, ScannedChannel>()
        private val iso = Charset.forName("ISO-8859-9")
        fun feedPacket(pkt: ByteArray) {
            if (pkt.size != 188 || pkt[0].toInt() != 0x47) return
            val pid = ((pkt[1].toInt() and 0x1F) shl 8) or (pkt[2].toInt() and 0xFF)
            if (pid != 0x0011 || (pkt[1].toInt() and 0x40) == 0) return
            val afc = (pkt[3].toInt() shr 4) and 3
            var pos = 4
            if (afc == 3) pos += 1 + (pkt[4].toInt() and 0xFF)
            if (pos >= 187) return
            val ptr = pkt[pos].toInt() and 0xFF
            val s = pos + 1 + ptr
            if (s + 12 >= 188 || (pkt[s].toInt() and 0xFF) != 0x42) return
            val slen = 3 + (((pkt[s + 1].toInt() and 0x0F) shl 8) or (pkt[s + 2].toInt() and 0xFF))
            val end = min(188, s + slen - 4)
            var i = s + 11
            while (i + 5 <= end) {
                val sid = ((pkt[i].toInt() and 0xFF) shl 8) or (pkt[i + 1].toInt() and 0xFF)
                val dlen = ((pkt[i + 3].toInt() and 0x0F) shl 8) or (pkt[i + 4].toInt() and 0xFF)
                var j = i + 5
                val dend = min(end, j + dlen)
                while (j + 2 <= dend) {
                    val tag = pkt[j].toInt() and 0xFF
                    val tlen = pkt[j + 1].toInt() and 0xFF
                    if (tag == 0x48 && j + 4 < dend) {
                        val stype = pkt[j + 2].toInt() and 0xFF
                        val plen = pkt[j + 3].toInt() and 0xFF
                        val np = j + 4 + plen
                        if (np < dend && stype != 0x02 && stype != 0x0C) {
                            val nlen = pkt[np].toInt() and 0xFF
                            if (nlen > 0 && np + 1 + nlen <= dend) {
                                val raw = pkt.copyOfRange(np + 1, np + 1 + nlen)
                                val name = decodeTr(raw, iso)
                                if (name.isNotEmpty() && !map.containsKey(sid)) {
                                    val t = when {
                                        name.contains("4K", true) || name.contains("UHD", true) -> "4K"
                                        stype == 0x19 || name.contains("HD", true) -> "FHD"
                                        else -> "HD"
                                    }
                                    map[sid] = ScannedChannel(map.size + 1, name, freq, pol, sr, sid, t)
                                }
                            }
                        }
                    }
                    j += 2 + tlen
                }
                i = dend
            }
        }
        fun finish(): List<ScannedChannel> = map.values.toList()
        private fun decodeTr(raw: ByteArray, iso: Charset): String {
            val start = if (raw.isNotEmpty() && (raw[0].toInt() and 0xFF) < 0x20) 1 else 0
            return String(raw, start, raw.size - start, iso).trim()
        }
    }

    private class Tkgs0xA7Reader(private val targetPid: Int) {
        private class Bucket(val ext: Int, var ver: Int) {
            var lastSection = 0
            var haveLast = false
            var complete = false
            val payload = arrayOfNulls<ByteArray>(32)
        }
        private val buckets = mutableListOf<Bucket>()
        private val sec = ArrayList<Byte>(4096)
        private var expected = 0
        private val iso = Charset.forName("ISO-8859-9")

        fun isComplete() = buckets.any { it.complete }

        fun feedPacket(pkt: ByteArray) {
            if (pkt.size != 188 || pkt[0].toInt() != 0x47) return
            val pid = ((pkt[1].toInt() and 0x1F) shl 8) or (pkt[2].toInt() and 0xFF)
            if (pid != targetPid) return
            val afc = (pkt[3].toInt() shr 4) and 3
            if (afc == 0 || afc == 2) return
            var pos = 4
            if (afc == 3) pos += 1 + (pkt[4].toInt() and 0xFF)
            if (pos >= 188) return
            feedPayload(pkt.copyOfRange(pos, 188), (pkt[1].toInt() and 0x40) != 0)
        }

        private fun completeSec() {
            if (sec.isNotEmpty() && (sec[0].toInt() and 0xFF) == 0xA7 && sec.size >= expected) {
                val arr = ByteArray(expected) { sec[it] }
                fileSection(arr)
            }
        }

        private fun feedPayload(pIn: ByteArray, starts: Boolean) {
            var payload = pIn
            if (starts) {
                if (payload.isEmpty()) return
                val ptr = payload[0].toInt() and 0xFF
                if (sec.isNotEmpty() && ptr in 1 until payload.size) {
                    val take = min(ptr, 4096 - sec.size)
                    for (k in 1..take) sec.add(payload[k])
                }
                if (expected > 0 && sec.size == expected) completeSec()
                sec.clear(); expected = 0
                if (1 + ptr >= payload.size) return
                payload = payload.copyOfRange(1 + ptr, payload.size)
            }
            var off = 0
            while (off < payload.size) {
                if (sec.isEmpty() && payload.size - off >= 3) {
                    expected = 3 + (((payload[off + 1].toInt() and 0x0F) shl 8) or (payload[off + 2].toInt() and 0xFF))
                    if (expected > 4096) { expected = 0; return }
                }
                val need = if (expected > 0) expected - sec.size else 3 - sec.size
                val take = min(payload.size - off, maxOf(0, need))
                if (take == 0) return
                for (k in 0 until take) sec.add(payload[off + k])
                off += take
                if (sec.size >= 3 && expected == 0) {
                    expected = 3 + (((sec[1].toInt() and 0x0F) shl 8) or (sec[2].toInt() and 0xFF))
                    if (expected > 4096) { sec.clear(); expected = 0; return }
                }
                if (expected > 0 && sec.size >= expected) {
                    completeSec(); sec.clear(); expected = 0
                }
            }
        }

        private fun fileSection(s: ByteArray) {
            if (s.size < 12 || (s[1].toInt() and 0x80) == 0) return
            val ext = ((s[3].toInt() and 0xFF) shl 8) or (s[4].toInt() and 0xFF)
            val ver = (s[5].toInt() shr 1) and 0x1F
            val cur = (s[5].toInt() and 1) != 0
            val num = s[6].toInt() and 0xFF
            val last = s[7].toInt() and 0xFF
            if (!cur || last >= 32 || num > last) return
            val body = s.copyOfRange(8, s.size - 4)
            if (body.isEmpty()) return
            var b = buckets.firstOrNull { it.ext == ext }
            if (b == null) {
                if (buckets.size >= 16) return
                b = Bucket(ext, ver).also { buckets.add(it) }
            }
            if (b.complete) return
            if (b.haveLast && b.ver != ver) {
                b.payload.fill(null); b.ver = ver; b.haveLast = false
            }
            b.lastSection = last; b.haveLast = true
            if (b.payload[num] == null) b.payload[num] = body
            if ((0..last).all { b.payload[it] != null }) b.complete = true
        }

        fun finish(): List<ScannedChannel> {
            var best = emptyList<ScannedChannel>()
            for (b in buckets) {
                if (!b.haveLast) continue
                val parts = b.payload.filterNotNull()
                if (parts.isEmpty()) continue
                val total = parts.sumOf { it.size }
                val blob = ByteArray(total)
                var pos = 0
                for (p in parts) { System.arraycopy(p, 0, blob, pos, p.size); pos += p.size }
                val lcnMap = readPids(blob)
                val svcs = readServices(blob, lcnMap)
                if (svcs.size > best.size) best = svcs
            }
            return best.sortedWith(compareBy({ if (it.num > 0) it.num else 9999 }, { it.name }))
                .mapIndexed { idx, c -> c.copy(num = if (c.num > 0) c.num else idx + 1) }
        }

        private fun readPids(blob: ByteArray): Map<Int, Int> {
            val map = HashMap<Int, Int>()
            var i = 0
            while (map.size < 700 && i + 8 <= blob.size) {
                if ((blob[i].toInt() and 0xFF) != 0x02 || (blob[i + 1].toInt() and 0xFF) != 0x80) { i++; continue }
                val len = blob[i + 2].toInt() and 0xFF
                val end = i + 3 + len
                if (len < 8 || end > blob.size || (blob[i + 5].toInt() and 0xFF) != 0x01) { i++; continue }
                val sid = ((blob[i + 3].toInt() and 0xFF) shl 8) or (blob[i + 4].toInt() and 0xFF)
                var lcn = 0
                if (i >= 2) {
                    val num = ((blob[i - 2].toInt() and 0xFF) shl 8) or (blob[i - 1].toInt() and 0xFF)
                    if (num in 1..2000) lcn = num
                }
                map[sid] = lcn
                i = end
            }
            return map
        }

        private fun bcd(d: ByteArray, start: Int, cnt: Int): Int {
            var v = 0
            for (k in 0 until cnt) {
                if (start + k >= d.size) return 0
                val b = d[start + k].toInt() and 0xFF
                val hi = b shr 4; val lo = b and 0x0F
                if (hi > 9 || lo > 9) return 0
                v = v * 100 + hi * 10 + lo
            }
            return v
        }

        private fun readServices(blob: ByteArray, lcnMap: Map<Int, Int>): List<ScannedChannel> {
            val out = mutableListOf<ScannedChannel>()
            val seen = HashSet<Int>()
            var freq = 0; var sr = 0; var pol = "H"
            var i = 0
            while (out.size < 700 && i + 8 <= blob.size) {
                if ((blob[i].toInt() and 0xFF) == 0x43 && (blob[i + 1].toInt() and 0xFF) == 0x0B && i + 13 <= blob.size) {
                    val carrier = bcd(blob, i + 2, 4) / 100
                    val rate = (bcd(blob, i + 9, 3) * 10 + ((blob[i + 12].toInt() and 0xFF) shr 4)) / 10
                    if (carrier in 10000..13000 && rate in 1000..45000) {
                        freq = carrier; sr = rate
                        pol = if (((blob[i + 8].toInt() shr 5) and 1) != 0) "V" else "H"
                        i += 13; continue
                    }
                }
                if (i + 6 >= blob.size || (blob[i + 3].toInt() and 0xFF) != 0x80 || (blob[i + 5].toInt() and 0xFF) != 0x48) { i++; continue }
                val outer = blob[i + 4].toInt() and 0xFF
                val dlen = blob[i + 6].toInt() and 0xFF
                val end = i + 5 + outer
                if (end > blob.size || dlen < 3) { i++; continue }
                val stype = blob[i + 7].toInt() and 0xFF
                val provLen = blob[i + 8].toInt() and 0xFF
                val np = i + 9 + provLen
                if (np >= blob.size || 3 + provLen + (blob[np].toInt() and 0xFF) != dlen) { i++; continue }
                val nlen = blob[np].toInt() and 0xFF
                if (nlen == 0 || nlen >= 64 || np + 1 + nlen > blob.size) { i++; continue }
                val sid = ((blob[i].toInt() and 0xFF) shl 8) or (blob[i + 1].toInt() and 0xFF)
                if (stype != 0x0C && stype != 0x02 && freq > 0 && seen.add(sid)) {
                    val raw = blob.copyOfRange(np + 1, np + 1 + nlen)
                    val start = if (raw.isNotEmpty() && (raw[0].toInt() and 0xFF) < 0x20) 1 else 0
                    val name = String(raw, start, raw.size - start, iso).trim()
                    val tag = when {
                        name.contains("4K", true) || name.contains("UHD", true) -> "4K"
                        stype == 0x19 || name.contains("HD", true) -> "FHD"
                        else -> "HD"
                    }
                    out.add(ScannedChannel(lcnMap[sid] ?: 0, name, freq, pol, sr, sid, tag))
                }
                i = end
            }
            return out
        }
    }

    private class EitReader(
        private val nowMap: ConcurrentHashMap<Int, String>,
        private val nextMap: ConcurrentHashMap<Int, String>,
        private val nextStartMap: ConcurrentHashMap<Int, Long>
    ) {
        private fun bcd(v: Int): Int = ((v shr 4) and 0x0F) * 10 + (v and 0x0F)
        private fun parseStartMs(buf: ByteArray, off: Int): Long {
            val mjd = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
            if (mjd < 40587) return 0L
            val hh = bcd(buf[off + 2].toInt() and 0xFF)
            val mm = bcd(buf[off + 3].toInt() and 0xFF)
            val ss = bcd(buf[off + 4].toInt() and 0xFF)
            return ((mjd - 40587).toLong() * 86400L + hh * 3600L + mm * 60L + ss) * 1000L
        }
        private val iso = Charset.forName("ISO-8859-9")
        fun feedPacket(acc: ByteArray, pos: Int) {
            val afc = (acc[pos + 3].toInt() shr 4) and 3
            var p = pos + 4
            if (afc == 3) p += 1 + (acc[pos + 4].toInt() and 0xFF)
            if (p >= pos + TS_PACKET_SIZE - 1) return
            val ptr = acc[p].toInt() and 0xFF
            val s = p + 1 + ptr
            if (s + 16 >= pos + TS_PACKET_SIZE) return
            val tid = acc[s].toInt() and 0xFF
            if (tid != 0x4E) return
            val slen = 3 + (((acc[s + 1].toInt() and 0x0F) shl 8) or (acc[s + 2].toInt() and 0xFF))
            val sid = ((acc[s + 3].toInt() and 0xFF) shl 8) or (acc[s + 4].toInt() and 0xFF)
            val secNum = acc[s + 6].toInt() and 0xFF
            val end = min(pos + TS_PACKET_SIZE, s + slen - 4)
            var i = s + 14
            if (i + 12 > end) return
            val descLoopLen = ((acc[i + 10].toInt() and 0x0F) shl 8) or (acc[i + 11].toInt() and 0xFF)
            var j = i + 12
            val dend = min(end, j + descLoopLen)
            while (j + 2 <= dend) {
                val tag = acc[j].toInt() and 0xFF
                val tlen = acc[j + 1].toInt() and 0xFF
                if (tag == 0x4D && j + 6 <= dend) {
                    val nameLen = acc[j + 5].toInt() and 0xFF
                    if (nameLen > 0 && j + 6 + nameLen <= dend) {
                        val raw = acc.copyOfRange(j + 6, j + 6 + nameLen)
                        val first = if (raw.isNotEmpty()) raw[0].toInt() and 0xFF else 0x20
                        val start = if (first < 0x20) 1 else 0
                        val cs = if (first == 0x15) Charsets.UTF_8 else iso
                        var title = String(raw, start, raw.size - start, cs).trim()
                        if (first != 0x15 && (title.contains("Å") || title.contains("Ã"))) {
                            try { title = String(raw, start, raw.size - start, Charsets.UTF_8).trim() } catch (_: Exception) {}
                        }
                        if (title.isNotEmpty()) {
                            if (secNum == 0) {
                                nowMap[sid] = title
                            } else if (secNum == 1) {
                                nextMap[sid] = title
                                val stMs = parseStartMs(acc, i + 2)
                                if (stMs > 0L) nextStartMap[sid] = stMs
                            }
                        }
                        break
                    }
                }
                j += 2 + tlen
            }
        }
    }
}
