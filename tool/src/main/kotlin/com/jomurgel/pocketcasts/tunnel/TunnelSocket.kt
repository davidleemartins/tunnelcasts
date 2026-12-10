package com.jomurgel.pocketcasts.tunnel

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketImpl
import java.net.UnknownHostException
import javax.net.SocketFactory

/**
 * A java.net.Socket whose bytes go over a TCP connection inside the tunnel.
 * OkHttp only needs a plain Socket; TLS is layered on top of it by the
 * platform's normal SSLSocketFactory, with normal certificate checks.
 *
 * It has no SocketImpl, so every method a client might call is overridden.
 */
internal class TunnelSocket(private val stack: NetStack) : Socket(null as SocketImpl?) {
    @Volatile private var conn: TcpConnection? = null
    @Volatile private var closed = false
    @Volatile private var inputShutdown = false
    @Volatile private var outputShutdown = false
    @Volatile private var timeoutMillis = 0
    private var remoteAddress: InetSocketAddress? = null
    private var tcpNoDelay = true
    private var keepAlive = false

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        if (closed) throw SocketException("Socket is closed")
        if (conn != null) throw SocketException("already connected")
        val target = endpoint as? InetSocketAddress ?: throw IllegalArgumentException("unsupported address type")
        val address = target.address ?: throw UnknownHostException(target.hostString)
        val raw = address.address
        if (raw.size != 4) throw SocketException("Only IPv4 goes through the tunnel.")
        conn = stack.connectTcp(Ipv4.fromBytes(raw), target.port, if (timeout <= 0) DEFAULT_CONNECT_MILLIS else timeout)
        remoteAddress = target
    }

    private fun connection(): TcpConnection {
        if (closed) throw SocketException("Socket is closed")
        return conn ?: throw SocketException("Socket is not connected")
    }

    private val input = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (inputShutdown) return -1
            return connection().read(b, off, len, timeoutMillis)
        }

        override fun available(): Int = if (inputShutdown || closed) 0 else conn?.available() ?: 0

        override fun close() = this@TunnelSocket.close()
    }

    private val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (outputShutdown) throw SocketException("Socket output is shutdown")
            connection().write(b, off, len)
        }

        override fun close() = this@TunnelSocket.close()
    }

    override fun getInputStream(): InputStream {
        connection()
        return input
    }

    override fun getOutputStream(): OutputStream {
        connection()
        return output
    }

    override fun close() {
        if (closed) return
        closed = true
        conn?.close()
    }

    override fun shutdownInput() {
        connection()
        inputShutdown = true
    }

    override fun shutdownOutput() {
        connection().shutdownOutput()
        outputShutdown = true
    }

    override fun isClosed() = closed
    override fun isConnected() = conn != null
    override fun isBound() = conn != null
    override fun isInputShutdown() = inputShutdown
    override fun isOutputShutdown() = outputShutdown

    override fun setSoTimeout(timeout: Int) {
        require(timeout >= 0) { "timeout can't be negative" }
        timeoutMillis = timeout
    }

    override fun getSoTimeout() = timeoutMillis

    override fun getInetAddress(): InetAddress? = remoteAddress?.address
    override fun getPort() = remoteAddress?.port ?: 0
    override fun getRemoteSocketAddress(): SocketAddress? = remoteAddress
    override fun getLocalAddress(): InetAddress = InetAddress.getByAddress(stack.address.toBytes())
    override fun getLocalPort() = conn?.localPort ?: -1
    override fun getLocalSocketAddress(): SocketAddress? = conn?.let { InetSocketAddress(localAddress, it.localPort) }

    override fun bind(bindpoint: SocketAddress?) {
        if (bindpoint != null) throw SocketException("binding isn't supported through the tunnel")
    }

    override fun setTcpNoDelay(on: Boolean) { tcpNoDelay = on }
    override fun getTcpNoDelay() = tcpNoDelay
    override fun setKeepAlive(on: Boolean) { keepAlive = on }
    override fun getKeepAlive() = keepAlive
    override fun setSoLinger(on: Boolean, linger: Int) = Unit
    override fun getSoLinger() = -1
    override fun setOOBInline(on: Boolean) = Unit
    override fun getOOBInline() = false
    override fun sendUrgentData(data: Int) = throw SocketException("urgent data isn't supported")
    override fun setSendBufferSize(size: Int) = Unit
    override fun getSendBufferSize() = 256 * 1024
    override fun setReceiveBufferSize(size: Int) = Unit
    override fun getReceiveBufferSize() = TcpConnection.RECEIVE_BUFFER
    override fun setTrafficClass(tc: Int) = Unit
    override fun getTrafficClass() = 0
    override fun setReuseAddress(on: Boolean) = Unit
    override fun getReuseAddress() = false
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) = Unit
    override fun getChannel(): java.nio.channels.SocketChannel? = null

    override fun toString() = "TunnelSocket[$remoteAddress]"

    companion object {
        private const val DEFAULT_CONNECT_MILLIS = 20_000
    }
}

/** Hands OkHttp sockets that connect through the tunnel. */
internal class TunnelSocketFactory(private val stack: NetStack) : SocketFactory() {
    override fun createSocket(): Socket = TunnelSocket(stack)

    override fun createSocket(host: String, port: Int): Socket =
        throw IOException("unresolved connect isn't supported; OkHttp resolves through TunnelDns")

    override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        TunnelSocket(stack).also { it.connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket(address, port)
}
