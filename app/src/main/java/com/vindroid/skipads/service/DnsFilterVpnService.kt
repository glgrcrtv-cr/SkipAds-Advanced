package com.vindroid.skipads.service

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.vindroid.skipads.data.engine.DnsBlocklist
import com.vindroid.skipads.data.engine.RuleRepository
import com.vindroid.skipads.nativecore.NativeCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Observable state of the local DNS filter, consumed by the UI. */
object DnsFilterState {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _ruleCount = MutableStateFlow(0)
    val ruleCount: StateFlow<Int> = _ruleCount.asStateFlow()

    private val _queries = MutableStateFlow(0)
    val queries: StateFlow<Int> = _queries.asStateFlow()

    private val _blocked = MutableStateFlow(0)
    val blocked: StateFlow<Int> = _blocked.asStateFlow()

    private val _recentBlocked = MutableStateFlow<List<String>>(emptyList())
    val recentBlocked: StateFlow<List<String>> = _recentBlocked.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    internal fun setRunning(value: Boolean) {
        _running.value = value
        if (value) {
            _queries.value = 0
            _blocked.value = 0
            _recentBlocked.value = emptyList()
            _error.value = null
        }
    }

    internal fun setRuleCount(value: Int) { _ruleCount.value = value }
    internal fun countQuery() { _queries.update { it + 1 } }
    internal fun setError(message: String?) { _error.value = message }

    internal fun countBlocked(host: String) {
        _blocked.update { it + 1 }
        _recentBlocked.update { (listOf(host) + it.filter { h -> h != host }).take(MAX_RECENT) }
    }

    private const val MAX_RECENT = 25
}

/**
 * Local DNS filter implemented as a VpnService. Only the (fake) DNS server address is routed into
 * the TUN device, so all other traffic keeps using the normal network untouched. Every DNS query
 * is checked against [DnsBlocklist]; blocked names get an NXDOMAIN reply, everything else is
 * forwarded to an upstream resolver through a protected socket.
 */
class DnsFilterVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var tun: ParcelFileDescriptor? = null
    private var readerThread: Thread? = null
    private var executor: ExecutorService? = null
    private var output: FileOutputStream? = null
    private val outputLock = Any()

    @Volatile private var running = false
    @Volatile private var blocklist: DnsBlocklist = DnsBlocklist.EMPTY
    // Handle of the Rust blocklist (0 = use the Kotlin one).
    @Volatile private var nativeDns: Long = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopFilter()
            return START_NOT_STICKY
        }
        startFilter()
        return START_STICKY
    }

    private fun startFilter() {
        if (running) return
        val builder = Builder()
            .setSession("SkipAds DNS")
            .setMtu(1500)
            .addAddress(VPN_ADDRESS, 32)
            .addDnsServer(VPN_DNS)
            .addRoute(VPN_DNS, 32)
            .setBlocking(true)
        // The app's own traffic (list downloads) must not go through its own filter.
        runCatching { builder.addDisallowedApplication(packageName) }

        val established = try {
            builder.establish()
        } catch (e: Exception) {
            Log.e(TAG, "establish() failed", e)
            null
        }
        if (established == null) {
            DnsFilterState.setError("No se pudo crear la VPN. Revisa el permiso VPN.")
            stopSelf()
            return
        }
        tun = established
        output = FileOutputStream(established.fileDescriptor)
        executor = Executors.newFixedThreadPool(WORKER_THREADS)
        running = true
        DnsFilterState.setRunning(true)

        val repository = RuleRepository.getInstance(this)
        scope.launch {
            repository.customFilters.collect { rules ->
                val handle = if (NativeCore.available) NativeCore.buildDnsBlocklist(rules) else 0L
                if (handle != 0L) {
                    val old = nativeDns
                    nativeDns = handle
                    if (old != 0L) NativeCore.nativeDnsFree(old)
                    DnsFilterState.setRuleCount(NativeCore.nativeDnsRuleCount(handle))
                } else {
                    val built = DnsBlocklist.build(rules)
                    blocklist = built
                    nativeDns = 0L
                    DnsFilterState.setRuleCount(built.ruleCount)
                }
            }
        }

        val input = FileInputStream(established.fileDescriptor)
        readerThread = Thread({ readLoop(input) }, "skipads-dns-reader").also { it.start() }
        Log.d(TAG, "DNS filter started")
    }

    private fun readLoop(input: FileInputStream) {
        val buffer = ByteArray(MAX_PACKET)
        try {
            while (running) {
                val length = input.read(buffer)
                if (length <= 0) continue
                val packet = buffer.copyOf(length)
                executor?.execute { runCatching { handlePacket(packet) }.onFailure { Log.w(TAG, "packet: ${it.message}") } }
            }
        } catch (e: Exception) {
            if (running) Log.w(TAG, "reader stopped: ${e.message}")
        }
    }

    private fun handlePacket(pkt: ByteArray) {
        val handle = nativeDns
        if (handle != 0L) {
            handlePacketNative(handle, pkt)
            return
        }
        handlePacketKotlin(pkt)
    }

    /** Rust path: parsing, blocklist lookup, NXDOMAIN and reply packets are built natively. */
    private fun handlePacketNative(handle: Long, pkt: ByteArray) {
        val out = NativeCore.nativeDnsProcess(handle, pkt, pkt.size) ?: return
        when (out[0].toInt()) {
            1 -> {
                val hostLength = ((out[1].toInt() and 0xFF) shl 8) or (out[2].toInt() and 0xFF)
                val host = String(out, 3, hostLength, Charsets.UTF_8)
                DnsFilterState.countQuery()
                DnsFilterState.countBlocked(host)
                Log.d(TAG, "blocked $host")
                val response = out.copyOfRange(3 + hostLength, out.size)
                synchronized(outputLock) { output?.write(response) }
            }
            2 -> {
                DnsFilterState.countQuery()
                val srcIp = out.copyOfRange(1, 5)
                val srcPort = ((out[5].toInt() and 0xFF) shl 8) or (out[6].toInt() and 0xFF)
                val reply = forward(out.copyOfRange(7, out.size)) ?: return
                val response = NativeCore.nativeBuildReply(srcIp, srcPort, reply, reply.size) ?: return
                synchronized(outputLock) { output?.write(response) }
            }
        }
    }

    private fun handlePacketKotlin(pkt: ByteArray) {
        if (pkt.size < 28 || (pkt[0].toInt() shr 4) != 4) return
        val ihl = (pkt[0].toInt() and 0x0F) * 4
        if (ihl < 20 || pkt.size < ihl + 8) return
        if (pkt[9].toInt() != 17) return // UDP only
        if (!matchesAddress(pkt, 16, VPN_DNS_BYTES)) return
        val srcPort = u16(pkt, ihl)
        val dstPort = u16(pkt, ihl + 2)
        if (dstPort != 53) return
        val udpLength = u16(pkt, ihl + 4)
        val dnsStart = ihl + 8
        val dnsEnd = minOf(pkt.size, ihl + udpLength)
        if (dnsEnd - dnsStart < 17) return
        val dns = pkt.copyOfRange(dnsStart, dnsEnd)

        val flags = u16(dns, 2)
        val questionCount = u16(dns, 4)
        if (flags and 0x8000 != 0 || questionCount < 1) return // not a query

        val parsed = parseQuestion(dns) ?: return
        DnsFilterState.countQuery()

        val rule = blocklist.blockingRule(parsed.name)
        val reply: ByteArray? = if (rule != null) {
            DnsFilterState.countBlocked(parsed.name)
            Log.d(TAG, "blocked ${parsed.name} by $rule")
            buildNxDomain(dns, parsed.questionEnd)
        } else {
            forward(dns)
        }
        if (reply == null) return

        val srcIp = pkt.copyOfRange(12, 16)
        val response = buildUdpPacket(VPN_DNS_BYTES, srcIp, 53, srcPort, reply)
        synchronized(outputLock) { output?.write(response) }
    }

    private class Question(val name: String, val questionEnd: Int)

    private fun parseQuestion(dns: ByteArray): Question? {
        var pos = 12
        val name = StringBuilder()
        while (true) {
            if (pos >= dns.size) return null
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) { pos++; break }
            if (len and 0xC0 != 0 || pos + 1 + len > dns.size) return null
            if (name.isNotEmpty()) name.append('.')
            for (i in 1..len) name.append((dns[pos + i].toInt() and 0xFF).toChar())
            pos += len + 1
        }
        if (pos + 4 > dns.size) return null
        return Question(name.toString(), pos + 4)
    }

    private fun buildNxDomain(query: ByteArray, questionEnd: Int): ByteArray {
        val reply = ByteArray(questionEnd)
        System.arraycopy(query, 0, reply, 0, questionEnd)
        reply[2] = 0x81.toByte() // QR=1, RD=1
        reply[3] = 0x83.toByte() // RA=1, RCODE=3 (NXDOMAIN)
        reply[4] = 0; reply[5] = 1 // QDCOUNT
        for (i in 6..11) reply[i] = 0 // AN/NS/AR counts
        return reply
    }

    private fun forward(query: ByteArray): ByteArray? {
        for (upstream in UPSTREAMS) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                if (!protect(socket)) continue
                socket.soTimeout = UPSTREAM_TIMEOUT_MS
                val address = InetAddress.getByName(upstream)
                socket.send(DatagramPacket(query, query.size, address, 53))
                val buf = ByteArray(MAX_PACKET)
                val response = DatagramPacket(buf, buf.size)
                socket.receive(response)
                return buf.copyOf(response.length)
            } catch (e: Exception) {
                Log.w(TAG, "upstream $upstream failed: ${e.message}")
            } finally {
                socket?.close()
            }
        }
        return null
    }

    private fun buildUdpPacket(srcIp: ByteArray, dstIp: ByteArray, srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
        val total = 20 + 8 + payload.size
        val b = ByteBuffer.allocate(total)
        b.put(0x45.toByte()).put(0.toByte())
        b.putShort(total.toShort())
        b.putShort(0)
        b.putShort(0x4000.toShort())
        b.put(64.toByte()).put(17.toByte())
        b.putShort(0)
        b.put(srcIp).put(dstIp)
        val array = b.array()
        val checksum = ipChecksum(array, 20)
        array[10] = (checksum shr 8).toByte()
        array[11] = checksum.toByte()
        b.putShort(srcPort.toShort())
        b.putShort(dstPort.toShort())
        b.putShort((8 + payload.size).toShort())
        b.putShort(0) // UDP checksum is optional over IPv4
        b.put(payload)
        return array
    }

    private fun ipChecksum(data: ByteArray, length: Int): Int {
        var sum = 0
        var i = 0
        while (i < length) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum.inv() and 0xFFFF
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun matchesAddress(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        for (i in expected.indices) if (data[offset + i] != expected[i]) return false
        return true
    }

    private fun stopFilter() {
        running = false
        val dnsHandle = nativeDns
        nativeDns = 0L
        if (dnsHandle != 0L) NativeCore.nativeDnsFree(dnsHandle)
        runCatching { tun?.close() }
        tun = null
        output = null
        readerThread?.interrupt()
        readerThread = null
        executor?.shutdownNow()
        executor = null
        DnsFilterState.setRunning(false)
        stopSelf()
        Log.d(TAG, "DNS filter stopped")
    }

    override fun onRevoke() {
        stopFilter()
        super.onRevoke()
    }

    override fun onDestroy() {
        if (running) stopFilter()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SkipAds.DnsVpn"
        const val ACTION_STOP = "com.vindroid.skipads.DNS_STOP"
        private const val VPN_ADDRESS = "10.77.0.2"
        private const val VPN_DNS = "10.77.0.1"
        private val VPN_DNS_BYTES = byteArrayOf(10, 77, 0, 1)
        private val UPSTREAMS = listOf("1.1.1.1", "8.8.8.8")
        private const val UPSTREAM_TIMEOUT_MS = 2500
        private const val MAX_PACKET = 32767
        private const val WORKER_THREADS = 6

        fun start(context: Context) {
            context.startService(Intent(context, DnsFilterVpnService::class.java))
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, DnsFilterVpnService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
