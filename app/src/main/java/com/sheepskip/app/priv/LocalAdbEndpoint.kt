package com.sheepskip.app.priv

import java.net.DatagramPacket
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit

/** Hotspot only. TTL zero confines the DNS-SD question to this phone. Accept only a local reply. */
internal object LocalAdbEndpoint {
    private val service = listOf("_adb-tls-connect", "_tcp", "local")
    private val query = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0) +
        service.joinToString("") { it.length.toChar().toString() + it }.toByteArray(Charsets.US_ASCII) +
        byteArrayOf(0, 0, 12, 0, 1)

    internal fun tlsPort(value: String?) = value?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }

    private fun publishedPort(): Int? = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", "service.adb.tls.port").start()
        try {
            if (!process.waitFor(350, TimeUnit.MILLISECONDS) || process.exitValue() != 0) null
            else process.inputStream.bufferedReader().use { tlsPort(it.readLine()) }
        } finally { process.destroy() }
    }.getOrNull()

    /** Read a single local DNS-SD reply. Require a live PTR and the matching SRV in the same datagram. */
    internal fun connectPort(bytes: ByteArray): Int? = runCatching {
        fun u8(at: Int) = bytes[at].toInt() and 255
        fun u16(at: Int) = u8(at) * 256 + u8(at + 1)
        require(bytes.size in 12..4096 && (u16(2) and 0xfa0f) == 0x8000)
        var cursor = 12
        fun name(): List<String> {
            val labels = mutableListOf<String>()
            var pos = cursor
            var end = -1
            var size = 0
            repeat(64) {
                val n = u8(pos)
                when {
                    n == 0 -> { cursor = if (end < 0) pos + 1 else end; return labels }
                    n >= 192 -> {
                        val offset = u16(pos) and 0x3fff
                        require(offset in 12 until pos)
                        if (end < 0) end = pos + 2
                        pos = offset
                    }
                    else -> {
                        size += n + 1
                        require(n <= 63 && size <= 254)
                        labels += String(bytes, pos + 1, n, Charsets.UTF_8).lowercase()
                        pos += n + 1
                    }
                }
            }
            error("invalid DNS name")
        }
        val questions = u16(4)
        val records = u16(6) + u16(8) + u16(10)
        require(questions <= 8 && records in 1..128)
        repeat(questions) { name(); cursor += 4 }
        val instances = mutableSetOf<List<String>>()
        val ports = mutableMapOf<List<String>, Int>()
        repeat(records) {
            val owner = name()
            val type = u16(cursor)
            val valid = (u16(cursor + 2) and 0x7fff) == 1 && (u16(cursor + 4) != 0 || u16(cursor + 6) != 0)
            val length = u16(cursor + 8)
            cursor += 10
            val end = cursor + length
            require(end <= bytes.size)
            if (valid && type == 12 && owner == service) {
                val instance = name()
                require(cursor == end)
                if (instance.size == 4 && instance.drop(1) == service) instances.add(instance)
            } else if (valid && type == 33 && length >= 7 && owner.drop(1) == service) {
                val port = u16(cursor + 4)
                cursor += 6
                require(name().isNotEmpty() && cursor == end)
                if (port > 0) ports[owner] = port
            }
            cursor = end
        }
        instances.mapNotNull { ports[it] }.distinct().singleOrNull()
    }.getOrNull()

    internal fun isWifiInterface(name: String) = name.startsWith("wlan") || name.startsWith("ap") ||
        name.startsWith("swlan") || name.startsWith("softap")

    // Called on a worker only at the existing discovery milestones. No persistent socket.
    fun lookup(report: (String) -> Unit = {}): Pair<Int, String>? {
        publishedPort()?.let { return it to "系统 TLS 属性" }
        val group = InetAddress.getByName("224.0.0.251")
        val addresses = mutableListOf<InetAddress>()
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filter { isWifiInterface(it.name) &&
                runCatching { it.isUp }.getOrDefault(false)
            }.flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }.take(3).let { addresses.addAll(it) }
        }.onFailure { report("读取热点接口失败（${it.javaClass.simpleName}）") }
        val count = addresses.size
        addresses.add(InetAddress.getByName("127.0.0.1"))
        val errors = mutableSetOf<String>()
        for (address in addresses) {
            val port = runCatching { queryInterface(address, group) }
                .onFailure { errors += it.javaClass.simpleName }.getOrNull()
            if (port != null) return port to "本机 DNS-SD"
        }
        report("热点可见 IPv4 地址数=$count，DNS-SD=${errors.joinToString().ifEmpty { "无匹配记录" }}")
        return null
    }

    private fun queryInterface(address: InetAddress, group: InetAddress): Int? {
        val network = NetworkInterface.getByInetAddress(address) ?: return null
        // A legacy ephemeral source port can yield no answer. Share the standard mDNS port briefly.
        MulticastSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(5353))
            socket.networkInterface = network
            socket.timeToLive = 0
            socket.joinGroup(InetSocketAddress(group, 5353), network)
            socket.send(DatagramPacket(query, query.size, group, 5353))
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(450)
            val data = ByteArray(4096)
            repeat(32) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return null
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
                val reply = DatagramPacket(data, data.size)
                socket.receive(reply)
                if (reply.address == address && reply.port == 5353 && reply.length >= 12 && data[2] < 0) {
                    connectPort(data.copyOf(reply.length))?.let { return it }
                }
            }
        }
        return null
    }
}
