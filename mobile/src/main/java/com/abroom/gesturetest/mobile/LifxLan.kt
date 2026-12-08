package com.abroom.gesturetest.mobile

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Minimal LIFX LAN protocol client (UDP port 56700): finds bulbs on the local Wi-Fi and sends
 * SetColor directly to them. No rate limit and almost no lag, but the phone must be on the
 * same Wi-Fi as the bulbs (and the network must allow device-to-device traffic).
 *
 * Bulbs are identified by their serial = MAC address, which is the same as the cloud API "id"
 * (e.g. "d073d5123456").
 */
class LifxLan {

    companion object {
        private const val PORT = 56700
        private const val SOURCE = 0x4757_5354          // any non-zero id for this app
        private const val TYPE_GET_SERVICE = 2
        private const val TYPE_STATE_SERVICE = 3
        private const val TYPE_SET_COLOR = 102
        private const val TYPE_LIGHT_SET_POWER = 117
        private const val HEADER_SIZE = 36
        private const val TAG = "LifxLan"
    }

    private val addresses = ConcurrentHashMap<String, InetAddress>()   // serial -> IP
    @Volatile var lastDiscoveryAt = 0L   // SystemClock.elapsedRealtime()
        private set
    @Volatile private var sequence = 0

    private val socket: DatagramSocket by lazy {
        DatagramSocket().apply {
            broadcast = true
            soTimeout = 200
        }
    }

    fun knows(serial: String) = addresses.containsKey(serial.lowercase())

    val knownCount: Int get() = addresses.size

    /** Broadcasts GetService and collects replies for [listenMs]. Returns how many bulbs answered. */
    suspend fun discover(listenMs: Long = 1_200): Int = withContext(Dispatchers.IO) {
        try {
            val msg = header(HEADER_SIZE, tagged = true, target = null, type = TYPE_GET_SERVICE).array()
            val broadcast = InetAddress.getByName("255.255.255.255")
            repeat(2) { socket.send(DatagramPacket(msg, msg.size, broadcast, PORT)) }

            val buf = ByteArray(128)
            val deadline = System.currentTimeMillis() + listenMs
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                if (packet.length < HEADER_SIZE) continue
                val bb = ByteBuffer.wrap(packet.data, 0, packet.length).order(ByteOrder.LITTLE_ENDIAN)
                val type = bb.getShort(32).toInt() and 0xFFFF
                if (type != TYPE_STATE_SERVICE) continue
                val serial = (8 until 14).joinToString("") { "%02x".format(packet.data[it]) }
                addresses[serial] = packet.address
            }
        } catch (e: Exception) {
            Log.w(TAG, "discovery failed", e)
        }
        lastDiscoveryAt = SystemClock.elapsedRealtime()
        addresses.size
    }

    /**
     * Sends SetColor to one bulb. hue 0-360, saturation/brightness 0-1, kelvin 1500-9000.
     * @return false if the bulb's local address isn't known (caller can fall back to the cloud).
     */
    suspend fun setColor(
        serial: String, hue: Double, saturation: Double, brightness: Double, kelvin: Int, durationMs: Int,
    ): Boolean = withContext(Dispatchers.IO) {
        val ip = addresses[serial.lowercase()] ?: return@withContext false
        try {
            val bb = header(HEADER_SIZE + 13, tagged = false, target = serialBytes(serial), type = TYPE_SET_COLOR)
            bb.put(0.toByte())                                                   // reserved
            bb.putShort(u16(hue / 360.0))
            bb.putShort(u16(saturation))
            bb.putShort(u16(brightness))
            bb.putShort(kelvin.coerceIn(1500, 9000).toShort())
            bb.putInt(durationMs)
            val msg = bb.array()
            socket.send(DatagramPacket(msg, msg.size, ip, PORT))
            true
        } catch (e: Exception) {
            Log.w(TAG, "setColor failed", e)
            false
        }
    }

    /**
     * Turns one bulb on or off (LightSetPower), keeping its color and brightness.
     * @return false if the bulb's local address isn't known.
     */
    suspend fun setPower(serial: String, on: Boolean, durationMs: Int = 0): Boolean = withContext(Dispatchers.IO) {
        val ip = addresses[serial.lowercase()] ?: return@withContext false
        try {
            val bb = header(HEADER_SIZE + 6, tagged = false, target = serialBytes(serial), type = TYPE_LIGHT_SET_POWER)
            bb.putShort((if (on) 0xFFFF else 0).toShort())
            bb.putInt(durationMs)
            val msg = bb.array()
            socket.send(DatagramPacket(msg, msg.size, ip, PORT))
            true
        } catch (e: Exception) {
            Log.w(TAG, "setPower failed", e)
            false
        }
    }

    private fun u16(fraction: Double): Short = (fraction.coerceIn(0.0, 1.0) * 65535).roundToInt().toShort()

    private fun serialBytes(serial: String): ByteArray {
        val hex = serial.lowercase()
        return ByteArray(8) { i -> if (i < 6 && hex.length >= 12) hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() else 0 }
    }

    /** 36-byte LIFX header (frame + frame address + protocol header), little-endian. */
    private fun header(size: Int, tagged: Boolean, target: ByteArray?, type: Int): ByteBuffer {
        val bb = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        // Frame: size, protocol=1024 | addressable | tagged, source
        bb.putShort(size.toShort())
        var protocol = 1024 or (1 shl 12)
        if (tagged) protocol = protocol or (1 shl 13)
        bb.putShort(protocol.toShort())
        bb.putInt(SOURCE)
        // Frame address: target (8), reserved (6), flags (no ack/response), sequence
        bb.put(target ?: ByteArray(8))
        bb.put(ByteArray(6))
        bb.put(0.toByte())
        sequence = (sequence + 1) and 0xFF
        bb.put(sequence.toByte())
        // Protocol header: reserved (8), type, reserved (2)
        bb.putLong(0L)
        bb.putShort(type.toShort())
        bb.putShort(0.toShort())
        return bb
    }
}
