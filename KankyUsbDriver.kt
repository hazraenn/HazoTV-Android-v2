package com.hazotv.app

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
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
    private var seq = 0
    @Volatile var connected = false
    @Volatile var streaming = false
    private var streamThread: Thread? = null

    fun findDevice(usbManager: UsbManager): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == VID && it.productId == PID }
    }

    fun open(usbManager: UsbManager, device: UsbDevice): Boolean {
        val c = usbManager.openDevice(device) ?: return false
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            c.claimInterface(intf, true)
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
            c.close()
            return false
        }
        conn = c
        connected = true
        return coldInit()
    }

    private fun nextSeq(): Int {
        seq = (seq + 1) and 0xFF
        return seq
    }

    private fun it930xCmd(cmd: Int, payload: ByteArray): ByteArray {
        val c = conn ?: return ByteArray(0)
        val tx = epTx ?: return ByteArray(0)
        val rx = epRx ?: return ByteArray(0)
        val total = 3 + payload.size
        val pkt = ByteArray(1 + total + 2)
        pkt[0] = total.toByte()
        pkt[1] = 0x00
        pkt[2] = cmd.toByte()
        pkt[3] = nextSeq().toByte()
        System.arraycopy(payload, 0, pkt, 4, payload.size)
        var csum = 0
        for (i in 1 until 4 + payload.size) csum = (csum + (pkt[i].toInt() and 0xFF)) and 0xFFFF
        pkt[pkt.size - 2] = ((csum shr 8) and 0xFF).toByte()
        pkt[pkt.size - 1] = (csum and 0xFF).toByte()
        c.bulkTransfer(tx, pkt, pkt.size, 1500)
        val buf = ByteArray(512)
        val n = c.bulkTransfer(rx, buf, buf.size, 1500)
        return if (n > 0) buf.copyOf(n) else ByteArray(0)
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
        val resp = it930xCmd(0x2A, byteArrayOf(len.toByte(), I2C_BUS.toByte(), addr.toByte()))
        return if (resp.size >= 3 + len + 2) resp.copyOfRange(3, 3 + len) else ByteArray(len)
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
            val fw = root.getJSONArray("it930x_fw_chunks")
            for (i in 0 until fw.length()) it930xCmd(0x29, hexToBytes(fw.getString(i)))
            it930xCmd(0x23, byteArrayOf())
            Thread.sleep(50)
            val regs = root.getJSONArray("it930x_reg_writes")
            for (i in 0 until regs.length()) it930xCmd(0x01, hexToBytes(regs.getString(i)))
            val i2c = root.getJSONArray("i2c_init")
            for (i in 0 until i2c.length()) {
                val arr = i2c.getJSONArray(i)
                i2cWrite(arr.getInt(0), hexToBytes(arr.getString(1)))
            }
            true
        } catch (_: Exception) {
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

    private fun avlReadBytes(reg: Int, len: Int): ByteArray {
        i2cWrite(AVL_ADDR, byteArrayOf((reg shr 16).toByte(), (reg shr 8).toByte(), reg.toByte()))
        return i2cRead(AVL_ADDR, len)
    }

    fun tuneTransponder(freqMhz: Int, pol: String, srKsps: Int): SignalStatus {
        if (!connected) return SignalStatus(false, 0, 0)
        val highBand = freqMhz >= 11700
        val lo = if (highBand) 10600 else 9750
        val ifMhz = abs(freqMhz - lo)
        val isH = pol.uppercase() == "H"

        // RDA5815M PLL
        val fw = ifMhz.toLong() * 0x12F68L
        val r0b = if (srKsps <= 3999) 0x44 else (0x40 or min(0x28, srKsps / 1000))
        i2cWrite(RDA_ADDR, byteArrayOf(0x07, ((fw shr 24) and 0xFF).toByte(), ((fw shr 16) and 0xFF).toByte(), ((fw shr 8) and 0xFF).toByte(), (fw and 0xFF).toByte(), r0b.toByte()))
        i2cWrite(RDA_ADDR, byteArrayOf(0x05, 0x70, 0x05))

        // LNB 13V/18V + 22kHz
        avlWriteU32(0x12000C, 1)
        avlWriteU32(0x120008, if (isH) 1 else 0)
        avlWriteU32(0x16C000, if (highBand) 0x01 else 0x00)
        Thread.sleep(40)

        avlWriteU16(0x000824, 0x0003)
        Thread.sleep(20)
        avlWriteU32(0x000840, srKsps * 1000)
        avlWriteU16(0x000824, 0x0002)

        repeat(25) {
            Thread.sleep(40)
            val st = getSignalStatus()
            if (st.locked) return st
        }
        return getSignalStatus()
    }

    fun getSignalStatus(): SignalStatus {
        if (!connected) return SignalStatus(false, 0, 0)
        val fec = avlReadBytes(0x000A00, 1).firstOrNull()?.toInt() ?: 0
        val demod = avlReadBytes(0x000A04, 1).firstOrNull()?.toInt() ?: 0
        val sync = avlReadBytes(0x000A08, 1).firstOrNull()?.toInt() ?: 0
        val locked = (fec == 1 && demod == 1 && sync == 1)
        return SignalStatus(locked, if (locked) 85 else 20, if (locked) 72 else 0)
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
        try { conn?.close() } catch (_: Exception) {}
        conn = null
    }
}
