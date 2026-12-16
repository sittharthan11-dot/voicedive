package com.voicedive.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Talks to the Google TV projector the same way the Google TV phone remote does
 * ("Android TV Remote protocol v2"): pair once with a code on 6467, then send
 * buttons / open apps / type text on 6466. All calls block: use a background thread.
 */
object Tv {
    private const val PAIR_PORT = 6467
    private const val REMOTE_PORT = 6466
    // ping, key, ime, power, volume, app links
    private const val FEATURES = 1L or 2L or 4L or 32L or 64L or 512L

    // Android key codes
    const val POWER = 26
    const val HOME = 3
    const val BACK = 4
    const val UP = 19
    const val DOWN = 20
    const val LEFT = 21
    const val RIGHT = 22
    const val OK = 23
    const val VOL_UP = 24
    const val VOL_DOWN = 25
    const val MUTE = 164
    const val PLAY_PAUSE = 85
    const val NEXT = 87
    const val PREVIOUS = 88

    @Volatile var isOn: Boolean? = null
    @Volatile var currentApp: String = ""
    @Volatile private var sock: SSLSocket? = null
    @Volatile private var imeCounter = 0L
    @Volatile private var fieldCounter = 0L
    private val lock = Any()
    private val writeLock = Any()

    private var pairSock: SSLSocket? = null
    private var pairHost: String = ""

    // ------------------------------------------------------------ discovery

    /** Looks for Google TV devices on the Wi-Fi for a few seconds. Returns (name, ip). */
    fun discover(ctx: Context, seconds: Long = 5): List<Pair<String, String>> {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val found = CopyOnWriteArrayList<Pair<String, String>>()
        val queue = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo != null) queue.add(serviceInfo)
            }
        }
        nsd.discoverServices("_androidtvremote2._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            val info = queue.poll(300, TimeUnit.MILLISECONDS) ?: continue
            val done = CountDownLatch(1)
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    done.countDown()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                    @Suppress("DEPRECATION")
                    val ip = serviceInfo?.host?.hostAddress
                    val name = serviceInfo?.serviceName ?: "Google TV"
                    if (ip != null && found.none { it.second == ip }) found.add(Pair(name, ip))
                    done.countDown()
                }
            })
            done.await(3, TimeUnit.SECONDS)
        }
        try {
            nsd.stopServiceDiscovery(listener)
        } catch (e: Exception) {
        }
        return found
    }

    // ------------------------------------------------------------ pairing

    private fun open(host: String, port: Int, pin: String?): SSLSocket {
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), 4000)
        val s = TvCert.sslContext(pin).socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.soTimeout = 10_000
        s.startHandshake()
        return s
    }

    private fun outer() = PbWriter().int(1, 2).int(2, 200)

    private fun send(s: SSLSocket, w: PbWriter) = Framing.write(s.outputStream, w.toBytes())

    private fun expect(s: SSLSocket, field: Int) {
        val m = PbMsg.parse(Framing.read(s.inputStream))
        val status = m.int(2)
        if (status != 200L) throw Exception("The projector refused (status $status). Try pairing again.")
        if (!m.has(field)) throw Exception("Unexpected reply from the projector.")
    }

    /** Step 1: the projector shows a 6-character code. */
    fun startPairing(host: String) {
        closePairing()
        val s = open(host, PAIR_PORT, null)
        pairSock = s
        pairHost = host
        send(s, outer().msg(10, PbWriter().str(1, "atvremote").str(2, "VoiceDive")))
        expect(s, 11)
        send(s, outer().msg(20, PbWriter().msg(1, PbWriter().int(1, 3).int(2, 6)).int(3, 1)))
        expect(s, 20)
        send(s, outer().msg(30, PbWriter().msg(1, PbWriter().int(1, 3).int(2, 6)).int(2, 1)))
        expect(s, 31)
        s.soTimeout = 0
    }

    private fun BigInteger.unsigned(): ByteArray {
        val b = toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Step 2: send the code the projector shows. */
    fun finishPairing(ctx: Context, code: String) {
        val s = pairSock ?: throw Exception("Tap Pair first so the projector shows a code.")
        val c = code.trim().uppercase().replace(" ", "")
        if (c.length != 6 || !c.all { it in "0123456789ABCDEF" }) {
            throw Exception("The code should be 6 characters (0-9, A-F).")
        }
        val clientKey = TvCert.ensure().second.publicKey as RSAPublicKey
        val serverCert = s.session.peerCertificates[0] as X509Certificate
        val serverKey = serverCert.publicKey as RSAPublicKey
        val md = MessageDigest.getInstance("SHA-256")
        md.update(clientKey.modulus.unsigned())
        md.update(clientKey.publicExponent.unsigned())
        md.update(serverKey.modulus.unsigned())
        md.update(serverKey.publicExponent.unsigned())
        md.update(hex(c.substring(2)))
        val h = md.digest()
        if ((h[0].toInt() and 0xFF) != c.substring(0, 2).toInt(16)) {
            throw Exception("That code doesn't match. Check the code on the projector and try again.")
        }
        s.soTimeout = 10_000
        send(s, outer().msg(40, PbWriter().bytes(1, h)))
        expect(s, 41)
        Prefs.setTv(ctx, pairHost, TvCert.fingerprint(serverCert))
        closePairing()
        disconnect()
    }

    private fun closePairing() {
        try {
            pairSock?.close()
        } catch (e: Exception) {
        }
        pairSock = null
    }

    // ------------------------------------------------------------ remote session

    fun isPaired(ctx: Context) = Prefs.tvHost(ctx).isNotBlank()

    fun disconnect() {
        try {
            sock?.close()
        } catch (e: Exception) {
        }
        sock = null
    }

    private fun connect(ctx: Context): SSLSocket {
        synchronized(lock) {
            sock?.let { if (!it.isClosed) return it }
            val host = Prefs.tvHost(ctx)
            if (host.isBlank()) throw Exception("Pair the projector first: VoiceDive app → Devices → Pair.")
            val s = try {
                open(host, REMOTE_PORT, Prefs.tvPin(ctx))
            } catch (e: java.net.SocketTimeoutException) {
                throw Exception("Can't reach the projector. Is it plugged in and on the same Wi-Fi?")
            } catch (e: java.net.ConnectException) {
                throw Exception("Can't reach the projector. Is it on, or in network standby?")
            } catch (e: javax.net.ssl.SSLException) {
                throw Exception("The projector didn't accept this device. Pair again: VoiceDive app → Devices → Pair.")
            }
            s.soTimeout = 0
            sock = s
            val ready = CountDownLatch(1)
            thread(isDaemon = true, name = "tv-reader") { readLoop(s, ready) }
            ready.await(4, TimeUnit.SECONDS)
            return s
        }
    }

    private fun write(s: SSLSocket, w: PbWriter) {
        synchronized(writeLock) { Framing.write(s.outputStream, w.toBytes()) }
    }

    private fun readLoop(s: SSLSocket, ready: CountDownLatch) {
        try {
            while (!s.isClosed) {
                val m = PbMsg.parse(Framing.read(s.inputStream))
                when {
                    m.has(1) -> {
                        val supported = m.msg(1)?.int(1) ?: FEATURES
                        val info = PbWriter().int(3, 1).str(4, "1").str(5, "atvremote").str(6, "1.0.0")
                        write(s, PbWriter().msg(1, PbWriter().int(1, FEATURES and supported).msg(2, info)))
                    }
                    m.has(2) -> write(s, PbWriter().msg(2, PbWriter().int(1, FEATURES)))
                    m.has(8) -> write(s, PbWriter().msg(9, PbWriter().int(1, m.msg(8)?.int(1) ?: 0)))
                    m.has(40) -> {
                        isOn = (m.msg(40)?.int(1) ?: 0L) != 0L
                        ready.countDown()
                    }
                    m.has(20) -> {
                        val inj = m.msg(20)
                        val app = inj?.msg(1)
                        if (app != null) {
                            imeCounter = app.int(1)
                            currentApp = app.str(12)
                        }
                        inj?.msg(2)?.let { fieldCounter = it.int(1) }
                    }
                    m.has(21) -> {
                        val b = m.msg(21)
                        if (b != null) {
                            if (imeCounter == 0L) imeCounter = b.int(1)
                            if (fieldCounter == 0L) fieldCounter = b.int(2)
                        }
                    }
                }
            }
        } catch (e: Exception) {
        } finally {
            ready.countDown()
            if (sock === s) sock = null
            try {
                s.close()
            } catch (e: Exception) {
            }
        }
    }

    /** Sends with one automatic reconnect if the old connection had dropped. */
    private fun sendRemote(ctx: Context, w: PbWriter) {
        try {
            write(connect(ctx), w)
        } catch (e: java.io.IOException) {
            disconnect()
            write(connect(ctx), w)
        }
    }

    fun key(ctx: Context, code: Int, times: Int = 1) {
        repeat(times.coerceIn(1, 30)) {
            sendRemote(ctx, PbWriter().msg(10, PbWriter().int(1, code.toLong()).int(2, 3)))
            if (times > 1) Thread.sleep(120)
        }
    }

    fun launch(ctx: Context, link: String) {
        sendRemote(ctx, PbWriter().msg(90, PbWriter().str(1, link)))
    }

    fun text(ctx: Context, t: String) {
        val ime = PbWriter().int(1, t.length.toLong()).int(2, t.length.toLong()).str(3, t)
        val edit = PbWriter().int(1, 1).msg(2, ime)
        sendRemote(ctx, PbWriter().msg(21, PbWriter().int(1, imeCounter).int(2, fieldCounter).msg(3, edit)))
    }

    fun powerOn(ctx: Context): String {
        connect(ctx)
        if (isOn == true) return "The projector is already on."
        key(ctx, POWER)
        isOn = true
        return "Turning the projector on."
    }

    fun powerOff(ctx: Context): String {
        connect(ctx)
        if (isOn == false) return "The projector is already off."
        key(ctx, POWER)
        isOn = false
        return "Turning the projector off."
    }
}
