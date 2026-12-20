// SPDX-License-Identifier: GPL-2.0-or-later
package org.aprsdroid.app

import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.aprsdroid.app.audio.Afsk1200PcmGenerator
import org.aprsdroid.app.audio.Ax25PacketEncoder
import org.aprsdroid.app.audio.FeedableAfskDecoder
import org.aprsdroid.app.audio.PcmFormat
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec as Audio
import org.aprsdroid.app.ic705.protocol.Ic705AuthPacketHeader
import org.aprsdroid.app.ic705.protocol.Ic705CivCommands
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoCodec
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacket
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec as Control
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec as Handshake
import org.aprsdroid.app.ic705.protocol.Ic705WireByteOrder as Wire
import org.aprsdroid.app.ic705.protocol.writeAuthPacketHeader
import org.aprsdroid.app.ic705.session.Ic705TxAudioPacketizer

/** Local radio peer; the app binds the same three ports on its Wi-Fi address, not loopback. */
internal class Loopback705 : Closeable {
    private val host = InetAddress.getByName("127.0.0.1")
    val port = (41000..49000).random()
    val frames = LinkedBlockingQueue<String>()
    val ptt = LinkedBlockingQueue<Boolean>()
    val error = AtomicReference<Throwable>()
    private val decoder = FeedableAfskDecoder(PcmFormat(Audio.SAMPLE_RATE_HZ)) {
        frames.add(it.toString(Charsets.ISO_8859_1).substringAfter("\u0003\u00f0"))
    }
    private val sockets = mutableListOf<DatagramSocket>()
    private val workers = mutableListOf<Thread>()
    private val channelLocks = Array(3) { Any() }
    private val peers = arrayOfNulls<InetSocketAddress>(3)
    private val ids = IntArray(3)
    private val radioIds = intArrayOf(0x33445566, 0x44556677, 0x55667711)
    private var audioSeq = 1

    init {
        try {
            repeat(3) { i -> sockets.add(DatagramSocket(port + i, host)) }
            sockets.forEachIndexed { index, socket ->
                workers += thread(name = "sim705-$index") {
                    try {
                        while (!socket.isClosed) {
                            val packet = DatagramPacket(ByteArray(2048), 2048)
                            socket.receive(packet)
                            val data = packet.data.copyOf(packet.length)
                            val source = packet.socketAddress as InetSocketAddress
                            if (source.port != socket.localPort) continue
                            synchronized(channelLocks[index]) {
                                val request = if (data.size == Control.PACKET_SIZE) Control.decode(data) else null
                                if (request?.type == Control.TYPE_ARE_YOU_THERE) {
                                    peers[index] = source
                                    ids[index] = request.senderId
                                    control(index, Control.TYPE_I_AM_HERE)
                                } else if (source == peers[index]) {
                                    receive(index, data)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (!socket.isClosed) error.compareAndSet(null, e)
                    }
                }
            }
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun send(i: Int, bytes: ByteArray) {
        sockets[i].send(DatagramPacket(bytes, bytes.size, checkNotNull(peers[i])))
    }

    private fun control(i: Int, type: Int) = send(i, Control.encode(Ic705ControlPacket(type, 1, radioIds[i], ids[i])))

    private fun receive(i: Int, data: ByteArray) {
        when {
            data.size == Control.PACKET_SIZE -> if (Control.decode(data).type == Control.TYPE_READY) {
                control(i, Control.TYPE_READY)
                if (i == 2) {
                    audioSeq = 1
                    repeat(6) {
                        Thread.sleep(20)
                        send(2, Audio.encode(audioSeq, radioIds[2], ids[2], audioSeq++, ByteArray(Audio.PCM_BYTES_PER_PACKET)))
                    }
                }
            }
            data.size == Handshake.PING_PACKET_SIZE -> {
                val ping = Handshake.decodePing(data)
                if (!ping.isReply) send(i, Handshake.encodePing(ping.copy(senderId = radioIds[i], receiverId = ids[i], isReply = true)))
            }
            i == 0 -> handshake(data)
            i == 1 && data.size == Ic705CivDatagramCodec.HEADER_SIZE + 8 -> {
                val command = Ic705CivDatagramCodec.decode(data)
                val on = command.civFrame.contentEquals(Ic705CivCommands.buildPttFrame(true))
                if (!on && !command.civFrame.contentEquals(Ic705CivCommands.buildPttFrame(false))) return
                val ack = byteArrayOf(-2, -2, 0xe0.toByte(), 0xa4.toByte(), 0xfb.toByte(), -3)
                send(i, Ic705CivDatagramCodec.encode(command.copy(senderId = radioIds[i], receiverId = ids[i], civFrame = ack)))
                ptt.add(on)
                Log.i("Sim705", "PTT $on")
            }
            i == 2 && data.size > Audio.HEADER_SIZE -> decoder.writePcm16Le(Audio.decode(data).pcmPayload)
        }
    }

    private fun handshake(data: ByteArray) {
        fun response(size: Int, request: Int = 0) = ByteArray(size).apply {
            writeAuthPacketHeader(this, size, Ic705AuthPacketHeader(
                Handshake.RESPONSE_TYPE, 1, radioIds[0], ids[0], Handshake.REQUEST_REPLY_RESPONSE,
                request, 1, Wire.readUInt16Be(data, 0x1a), 0x23456789,
            ))
        }
        when (data.size) {
            Handshake.LOGIN_REQUEST_PACKET_SIZE -> send(0, response(Handshake.LOGIN_RESPONSE_PACKET_SIZE))
            Handshake.TOKEN_PACKET_SIZE -> if (data[0x15].toInt() == Handshake.TOKEN_REQUEST_CONFIRM) {
                send(0, response(Ic705ConnectionInfoCodec.PACKET_SIZE, 3))
            }
            Ic705ConnectionInfoCodec.PACKET_SIZE -> send(0, response(Handshake.STATUS_PACKET_SIZE).apply {
                Wire.writeUInt16Be(this, 0x42, port + 1)
                Wire.writeUInt16Be(this, 0x46, port + 2)
            })
        }
    }

    fun disconnect() = synchronized(channelLocks[0]) { control(0, Control.TYPE_DISCONNECT) }

    fun acknowledge(number: String) = synchronized(channelLocks[2]) {
        val packet = Ax25PacketEncoder.create("N0TEST", "APRS", payload = ":N0CALL-10:ack$number".toByteArray())
        val samples = Afsk1200PcmGenerator().generateSamples(packet)
        val tx = Ic705TxAudioPacketizer(radioIds[2], ids[2], audioSeq, audioSeq)
        tx.packetize(samples, trailingSilenceMs = 200).forEach {
            send(2, it)
            Thread.sleep(20)
        }
        audioSeq = tx.audioSequence
    }

    override fun close() {
        sockets.forEach { it.close() }
        workers.forEach { it.join(1000) }
        decoder.close()
    }
}
