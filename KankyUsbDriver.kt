package com.hazotv.app

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import android.os.Build
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
    }

    data class SignalStatus(val locked: Boolean, val strengthPct: Int, val qualityPct: Int)

    private var conn: UsbDeviceConnection? = null
    private var epTx: UsbEndpoint? = null
    private var epRx: UsbEndpoint? = null
    private var epTs: UsbEndpoint? = null
    private var seq = 0xFF
    private val cmdLock = Any()

    @Volatile var connected = false
    @Volatile var demodReady = false
    @Volatile var streaming = false
    var lastError: String = ""
    private var streamThread: Thread? = null

    fun findDevice(usbManager: UsbManager): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }
    }

    fun getDiagnostics(usbManager: UsbManager): String {
        val list = usbManager.deviceList.values
        val sb = StringBuilder()
        sb.append("Bağlı: $connected | Demod: $demodReady\n")
        sb.append("Durum: ${lastError.ifEmpty { "Bekleniyor" }}\n")
        sb.append("USB Cihaz Sayısı: ${list.size}\n")
        if (list.isEmpty()) {
            sb.append("Hiç USB OTG cihazı algılanmadı.\n")
            sb.append("• Telefon Ayarlarından 'OTG Bağlantısı'nı açın.\n")
            sb.append("• Bazı telefonlar pasif OTG adaptörüne güç vermez; harici beslemeli (Y-kablo/OTG hub) gerekebilir.")
        } else {
            for (d in list) {
                val hasPerm = usbManager.hasPermission(d)
                sb.append("• VID=0x${d.vendorId.toString(16).uppercase()} PID=0x${d.productId.toString(16).uppercase()} | İzin=$hasPerm | If=${d.interfaceCount}\n")
                for (i in 0 until d.interfaceCount) {
                    val intf = d.getInterface(i)
                    val eps = (0 until intf.endpointCount).joinToString(",") {
                        "0x${intf.getEndpoint(it).address.toString(16)}"
                    }
                    sb.append("   If#$i(alt=${intf.alternateSetting}): [$eps]\n")
                }
            }
        }
        return sb.toString().trim()
    }

    fun open(usbManager: UsbManager, device: UsbDevice): Boolean {
        lastError = ""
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
            lastError = "Endpoint eksik (claimed=$claimed, TX=${epTx != null}, RX=${epRx != null}, TS=${epTs != null})"
            c.close()
            return false
        }
        conn = c
        connected = true
        seq = 0xFF
        return coldInit()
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

    private fun it930xCmd(cmd: Int, payload: ByteArray, timeoutMs: Int = 1500): ByteArray {
        val c = conn ?: throw IllegalStateException("USB kapalı")
        val tx = epTx ?: throw IllegalStateException("EP_TX yok")
        val rx = epRx ?: throw IllegalStateException("EP_RX yok")
        synchronized(cmdLock) {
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

            val buf = ByteArray(512)
            val rd = c.bulkTransfer(rx, buf, buf.size, timeoutMs)
            if (rd < 5) throw IllegalStateException("kısa yanıt ($rd bayt) cmd=0x${cmd.toString(16)}")
            if (buf[2].toInt() != 0) throw IllegalStateException("IT9300 durum=0x${buf[2].toInt() and 0xFF}")
            return buf.copyOfRange(3, rd - 2)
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

    private fun coldInit(): Boolean {
        return try {
            val jsonStr = context.assets.open("kanky_cold_init.json").bufferedReader().use { it.readText() }
            val root = JSONObject(jsonStr)

            val fwInfo = try { it930xCmd(0x09, byteArrayOf(0x01)) } catch (_: Exception) { ByteArray(0) }
            val needsFw = fwInfo.size < 4 || fwInfo.all { it.toInt() == 0 }
            if (needsFw) {
                val fw = root.getJSONArray("it9300_fw_chunks")
                for (i in 0 until fw.length()) {
                    it930xCmd(0x29, hexToBytes(fw.getString(i)), 2000)
                }
                it930xCmd(0x23, byteArrayOf(), 2000)
                Thread.sleep(50)
            }

            val regs = root.getJSONArray("it9300_reg_writes")
            for (i in 0 until regs.length()) {
                it930xCmd(0x01, hexToBytes(regs.getString(i)))
            }
            Thread.sleep(50)

            val i2c = root.getJSONArray("avl_rda_i2c_writes")
            for (i in 0 until i2c.length()) {
                val arr = i2c.getJSONArray(i)
                val addr = arr.getInt(0)
                val hex = arr.getString(1)
                i2cWrite(addr, hexToBytes(hex))
                if (addr == AVL_ADDR) {
                    if (hex == "0002000018") waitAvlReady(1500)
                    else if (hex == "0002000001") waitAvlReady(800)
                    else if (hex == "11005000200000") Thread.sleep(20)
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

    private fun waitAvlReady(timeoutMs: Long = 1000L) {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            val r = avlReadBytes(0x000200, 2)
            if (r.size >= 2 && r[0].toInt() == 0 && r[1].toInt() == 0) return
            Thread.sleep(10)
        }
    }

    private fun tuneRda5815m(ifMhz: Int, srKsps: Int) {
        avlWriteU32(0x11801C, 0x00000107)
        i2cWrite(RDA_ADDR, byteArrayOf(0x05, 0x00))
        i2cWrite(RDA_ADDR, byteArrayOf(0x05, 0x70))

        val fw = ifMhz.toLong() * 0x12F68L
        val r0b = if (srKsps <= 3999) 0x44 else (0x40 or min(0x28, srKsps / 1000))
        i2cWrite(RDA_ADDR, byteArrayOf(0x07, ((fw shr 24) and 0xFF).toByte(), ((fw shr 16) and 0xFF).toByte(), ((fw shr 8) and 0xFF).toByte(), (fw and 0xFF).toByte(), r0b.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x05, 0x70, 0x05))
        Thread.sleep(15)
        avlWriteU32(0x11801C, 0x00000100)
    }

    fun tuneTransponder(freqMhz: Int, pol: String, srKsps: Int, lnbLow: Int = 9750, lnbHigh: Int = 10600, diseqcPort: Int = 0): SignalStatus {
        if (!connected || !demodReady) return SignalStatus(false, 0, 0)
        val highBand = freqMhz >= 11700
        val lo = if (highBand) lnbHigh else lnbLow
        val ifMhz = abs(freqMhz - lo)
        val isH = pol.uppercase() == "H"

        try {
            tuneRda5815m(ifMhz, srKsps)

            avlWriteU32(0x12000C, 0)
            avlWriteU32(0x120008, 0)
            avlWriteU32(0x12000C, 1)
            avlWriteU32(0x120008, if (isH) 1 else 0)

            val ctrl = ByteBuffer.wrap(avlReadBytes(0x16C000, 4)).order(ByteOrder.BIG_ENDIAN).int
            avlWriteU32(0x16C000, if (highBand) (ctrl or 0x01) else (ctrl and 0x01.inv()))
            Thread.sleep(40)

            waitAvlReady()
            avlWriteU16(0x000200, 0x0003)
            waitAvlReady()

            avlWriteBytes(0x000851, byteArrayOf(0x00))
            avlWriteBytes(0x000852, byteArrayOf(0x01))
            avlWriteU32(0x000840, srKsps * 1000)
            avlWriteU32(0x000830, 0x00000000)
            avlWriteU32(0x00085C, 0x00800000)
            avlWriteBytes(0xA00605, byteArrayOf(0xFF.toByte()))
            avlWriteBytes(0xA0060A, byteArrayOf(0x00))
            avlWriteBytes(0xA00604, byteArrayOf(0x00))

            waitAvlReady()
            avlWriteU16(0x000200, 0x0002)
            waitAvlReady()

            repeat(30) {
                Thread.sleep(40)
                val st = getSignalStatus()
                if (st.locked) return st
            }
        } catch (e: Exception) {
            lastError = e.message ?: e.toString()
        }
        return getSignalStatus()
    }

    fun getSignalStatus(): SignalStatus {
        if (!connected || !demodReady) return SignalStatus(false, 0, 0)
        return try {
            val fec = avlReadBytes(0x000A00, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val demod = avlReadBytes(0x000A04, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val sync = avlReadBytes(0x000A08, 1).firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val snrBytes = avlReadBytes(0x000A42, 2)
            val snrRaw = if (snrBytes.size >= 2) ByteBuffer.wrap(snrBytes).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF else 0
            val locked = (fec == 1 && demod == 1 && sync == 1)
            val snrDb = snrRaw / 100.0
            val q = if (locked) min(100, ((snrDb / 18.0) * 100).toInt().coerceAtLeast(10)) else 0
            SignalStatus(locked, if (locked) 85 else 20, q)
        } catch (_: Exception) {
            SignalStatus(false, 0, 0)
        }
    }

    fun startUdpStream(udpPort: Int = 12345) {
        if (streaming || !connected) return
        streaming = true
        streamThread = Thread {
            val sock = DatagramSocket()
            val addr = InetAddress.getByName("127.0.0.1")
            val buf = ByteArray(16384)
            val c = conn
            val ep = epTs
            while (streaming && c != null && ep != null) {
                val n = c.bulkTransfer(ep, buf, buf.size, 400)
                if (n > 0) {
                    var pos = 0
                    while (pos < n) {
                        val chunk = min(1316, n - pos)
                        sock.send(DatagramPacket(buf, pos, chunk, addr, udpPort))
                        pos += chunk
                    }
                }
            }
            sock.close()
        }.apply { isDaemon = true; start() }
    }

    fun close() {
        streaming = false
        connected = false
        demodReady = false
        try { conn?.close() } catch (_: Exception) {}
        conn = null
    }
}
