package io.sageki.rainbow.core

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

enum class MagekiMode {
    TCP,
    UDP,
}

data class MagekiConfig(
    val mode: MagekiMode = MagekiMode.TCP,
    val host: String = "127.0.0.1",
    val port: Int = MagekiProtocol.DEFAULT_PORT,
)

/**
 * Bidirectional Mageki TCP/UDP transport speaking directly to SaGEKI MU3.MagekiControllerService.
 */
class MagekiTransport(
    private val config: MagekiConfig,
    private val listener: Listener,
) : Closeable {

    interface Listener {
        fun onConnectedChanged(connected: Boolean)
        fun onGameFrame(frame: MagekiProtocol.GameFrame)
        fun onError(message: String)
    }

    private data class TxItem(
        val payload: ByteArray,
        val allowWhenDisconnected: Boolean,
    )

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val sendLock = Any()
    private val sendQueue = LinkedBlockingQueue<TxItem>(512)
    private val token: Int = SecureRandom().nextInt(254) + 1

    @Volatile
    private var lastRxMs: Long = 0L

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var udpSocket: DatagramSocket? = null

    @Volatile
    private var udpTargetAddress: InetAddress? = null

    private var workerThread: Thread? = null
    private var heartbeatThread: Thread? = null
    private var txThread: Thread? = null

    val isConnected: Boolean
        get() = connected.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({
            when (config.mode) {
                MagekiMode.TCP -> runTcpServer()
                MagekiMode.UDP -> runUdpClient()
            }
        }, "Mageki-Worker-${config.mode}").apply { start() }

        heartbeatThread = Thread({
            runHeartbeatLoop()
        }, "Mageki-Heartbeat-${config.mode}").apply { start() }

        txThread = Thread({
            runTxLoop()
        }, "Mageki-Tx-${config.mode}").apply { start() }
    }

    fun sendFrame(payload: ByteArray, allowWhenDisconnected: Boolean = false) {
        if (!running.get()) return
        if (!allowWhenDisconnected && !connected.get()) return
        val item = TxItem(payload, allowWhenDisconnected)
        if (!sendQueue.offer(item)) {
            sendQueue.poll()
            sendQueue.offer(item)
        }
    }

    private fun runTxLoop() {
        while (running.get()) {
            val item = try {
                sendQueue.take()
            } catch (_: InterruptedException) {
                break
            }
            if (!running.get()) break
            if (!item.allowWhenDisconnected && !connected.get()) continue
            writeDirect(item.payload)
        }
    }

    private fun writeDirect(payload: ByteArray) {
        if (!running.get()) return
        when (config.mode) {
            MagekiMode.TCP -> synchronized(sendLock) {
                val sock = clientSocket ?: return
                try {
                    val out = sock.getOutputStream()
                    out.write(payload)
                    out.flush()
                } catch (_: IOException) {
                    dropTcpClientLocked()
                }
            }

            MagekiMode.UDP -> synchronized(sendLock) {
                val sock = udpSocket ?: return
                val addr = udpTargetAddress ?: return
                try {
                    sock.send(DatagramPacket(payload, payload.size, addr, config.port))
                } catch (_: IOException) {
                }
            }
        }
    }

    fun sendFrames(frames: List<ByteArray>) {
        if (frames.isEmpty() || !running.get() || !connected.get()) return
        if (frames.size == 1) {
            sendFrame(frames[0])
            return
        }
        when (config.mode) {
            MagekiMode.TCP -> {
                var totalLen = 0
                for (f in frames) totalLen += f.size
                val combined = ByteArray(totalLen)
                var pos = 0
                for (f in frames) {
                    System.arraycopy(f, 0, combined, pos, f.size)
                    pos += f.size
                }
                sendFrame(combined)
            }

            MagekiMode.UDP -> {
                for (f in frames) sendFrame(f)
            }
        }
    }

    private fun runHeartbeatLoop() {
        val hello = MagekiProtocol.encodeHello(token)
        while (running.get()) {
            val now = System.currentTimeMillis()
            if (config.mode == MagekiMode.UDP || clientSocket != null) {
                sendFrame(hello, allowWhenDisconnected = true)
                if (connected.get() && (now - lastRxMs) > DISCONNECT_TIMEOUT_MS) {
                    if (config.mode == MagekiMode.TCP) {
                        synchronized(sendLock) { dropTcpClientLocked() }
                    } else {
                        setConnected(false)
                    }
                }
            }
            try {
                Thread.sleep(HEARTBEAT_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun runTcpServer() {
        val srv = try {
            ServerSocket().apply {
                reuseAddress = true
                soTimeout = 500
                bind(InetSocketAddress(config.host, config.port))
            }
        } catch (t: Throwable) {
            listener.onError("TCP bind failed (${config.host}:${config.port}): ${t.message}")
            return
        }
        serverSocket = srv

        try {
            while (running.get()) {
                val client = try {
                    srv.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }

                client.tcpNoDelay = true
                client.soTimeout = 500
                synchronized(sendLock) {
                    dropTcpClientLocked()
                    clientSocket = client
                    lastRxMs = System.currentTimeMillis()
                }
                sendFrame(MagekiProtocol.encodeHello(token), allowWhenDisconnected = true)
                readTcpClient(client)
            }
        } finally {
            synchronized(sendLock) { dropTcpClientLocked() }
            try {
                srv.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun readTcpClient(client: Socket) {
        val input = try {
            client.getInputStream()
        } catch (_: IOException) {
            return
        }
        val buf = ByteArray(2048)
        var buffered = 0
        val tmp = ByteArray(512)

        while (running.get()) {
            val n = try {
                input.read(tmp)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            if (n <= 0) break

            lastRxMs = System.currentTimeMillis()
            if (buffered + n > buf.size) {
                buffered = 0
            }
            System.arraycopy(tmp, 0, buf, buffered, n)
            buffered += n

            var offset = 0
            while (offset < buffered) {
                val decoded = try {
                    MagekiProtocol.tryDecodeFrame(buf, offset, buffered - offset)
                } catch (_: IllegalArgumentException) {
                    offset += 1
                    continue
                } ?: break

                offset += decoded.consumed
                handleDecodedFrame(decoded.frame)
            }

            if (offset > 0) {
                val remaining = buffered - offset
                if (remaining > 0) {
                    System.arraycopy(buf, offset, buf, 0, remaining)
                }
                buffered = remaining
            }
        }
        synchronized(sendLock) { dropTcpClientLocked() }
    }

    private fun runUdpClient() {
        val addr = try {
            InetAddress.getByName(config.host)
        } catch (t: Throwable) {
            listener.onError("Invalid UDP host ${config.host}: ${t.message}")
            return
        }
        udpTargetAddress = addr

        val sock = try {
            DatagramSocket().apply { soTimeout = 500 }
        } catch (t: Throwable) {
            listener.onError("UDP socket failed: ${t.message}")
            return
        }
        udpSocket = sock

        val rxBuf = ByteArray(1024)
        val packet = DatagramPacket(rxBuf, rxBuf.size)
        try {
            while (running.get()) {
                try {
                    sock.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    break
                }

                lastRxMs = System.currentTimeMillis()
                val decoded = try {
                    MagekiProtocol.tryDecodeFrame(packet.data, packet.offset, packet.length)
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (decoded != null) {
                    handleDecodedFrame(decoded.frame)
                }
            }
        } finally {
            setConnected(false)
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handleDecodedFrame(frame: MagekiProtocol.GameFrame) {
        if (frame is MagekiProtocol.GameFrame.Hello && frame.token == token) {
            if (!connected.get()) {
                setConnected(true)
                sendFrame(MagekiProtocol.encodeRequestValues(), allowWhenDisconnected = true)
            }
        }
        listener.onGameFrame(frame)
    }

    private fun dropTcpClientLocked() {
        clientSocket?.let {
            try {
                it.close()
            } catch (_: IOException) {
            }
        }
        clientSocket = null
        sendQueue.clear()
        setConnected(false)
    }

    private fun setConnected(value: Boolean) {
        if (connected.getAndSet(value) != value) {
            listener.onConnectedChanged(value)
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        heartbeatThread?.interrupt()
        txThread?.interrupt()
        sendQueue.clear()
        synchronized(sendLock) { dropTcpClientLocked() }
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        workerThread?.interrupt()
    }

    companion object {
        private const val HEARTBEAT_INTERVAL_MS = 400L
        private const val DISCONNECT_TIMEOUT_MS = 1500L
    }
}
