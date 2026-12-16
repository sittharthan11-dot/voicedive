package com.voicedive.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Phone <-> tablet link over your home Wi-Fi. Each device runs a tiny server and
 * announces itself; commands are signed with the shared link code so nothing else
 * on the network can send them.
 */
object Link {
    const val PORT = 47321
    private const val TYPE = "_voicedive._tcp."

    /** role ("phone"/"tab") -> IP address, filled by discovery. */
    val peers = ConcurrentHashMap<String, String>()

    @Volatile private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var registered = false
    private var discovering = false

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (server == null) {
            thread(isDaemon = true, name = "link-server") {
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress(PORT))
                    server = ss
                    while (!ss.isClosed) {
                        val c = ss.accept()
                        thread(isDaemon = true) { serve(app, c) }
                    }
                } catch (e: Exception) {
                    server = null
                }
            }
        }
        try {
            val m = nsd ?: app.getSystemService(NsdManager::class.java)
            nsd = m
            if (!registered) {
                val info = NsdServiceInfo().apply {
                    serviceName = "VoiceDive-" + Prefs.role(app)
                    serviceType = TYPE
                    port = PORT
                }
                m.registerService(info, NsdManager.PROTOCOL_DNS_SD, object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {}
                    override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                        registered = false
                    }
                    override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {}
                    override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                })
                registered = true
            }
            if (!discovering) {
                m.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(serviceType: String?) {}
                    override fun onDiscoveryStopped(serviceType: String?) {
                        discovering = false
                    }
                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                        discovering = false
                    }
                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                    override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                        try {
                            found(serviceInfo)
                        } catch (e: Throwable) {
                            RunLog.add("Link discovery problem: ${e.message}")
                        }
                    }

                    private fun found(serviceInfo: NsdServiceInfo?) {
                        val name = serviceInfo?.serviceName ?: return
                        if (!name.startsWith("VoiceDive-")) return
                        val role = name.removePrefix("VoiceDive-").substringBefore(" ")
                        if (role == Prefs.role(app)) return
                        @Suppress("DEPRECATION")
                        m.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                            override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                                try {
                                    @Suppress("DEPRECATION")
                                    val ip = serviceInfo?.host?.hostAddress ?: return
                                    peers[role] = ip
                                } catch (e: Throwable) {
                                }
                            }
                        })
                    }
                })
                discovering = true
            }
        } catch (e: Throwable) {
            RunLog.add("Link start problem: ${e.message}")
        }
    }

    private fun sign(code: String, text: String, from: String, ts: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
        return mac.doFinal("$text|$from|$ts".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun serve(ctx: Context, c: Socket) {
        try {
            c.use { sock ->
                sock.soTimeout = 15_000
                val line = BufferedReader(InputStreamReader(sock.getInputStream())).readLine() ?: return
                val reply = try {
                    handleIncoming(ctx, JSONObject(line))
                } catch (e: Exception) {
                    "Problem: ${e.message}"
                }
                val w = sock.getOutputStream().bufferedWriter()
                w.write(JSONObject().put("msg", reply).toString())
                w.write("\n")
                w.flush()
            }
        } catch (e: Exception) {
        }
    }

    private fun handleIncoming(ctx: Context, j: JSONObject): String {
        val code = Prefs.linkCode(ctx)
        if (code.isBlank()) return "That device has no link code yet. Set the same link code on both devices."
        val text = j.optString("text")
        val from = j.optString("from")
        val ts = j.optLong("ts")
        if (abs(System.currentTimeMillis() - ts) > 120_000) return "Rejected: the two devices' clocks disagree."
        val expected = sign(code, text, from, ts)
        if (!MessageDigest.isEqual(expected.toByteArray(), j.optString("sig").toByteArray())) {
            return "Rejected: the link codes don't match. Set the same link code on both devices."
        }
        if (text == "__ping__") return "Linked and ready."
        RunLog.add("From $from: $text")
        return Router.handleNow(ctx, text, Router.Target.AUTO, fromPeer = true)
    }

    /** Sends a command to the other device and returns its answer. Blocks. */
    fun send(ctx: Context, text: String): String {
        val other = Prefs.otherRole(ctx)
        val code = Prefs.linkCode(ctx)
        if (code.isBlank()) throw Exception("Set a link code first: VoiceDive app → Devices → Link.")
        val host = Prefs.peerIp(ctx).ifBlank { peers[other] ?: "" }
        if (host.isBlank()) {
            start(ctx)
            throw Exception("Can't find your $other. Open VoiceDive on it and keep both on the same Wi-Fi.")
        }
        val ts = System.currentTimeMillis()
        val me = Prefs.role(ctx)
        val body = JSONObject().put("text", text).put("from", me).put("ts", ts).put("sig", sign(code, text, me, ts))
        Socket().use { s ->
            try {
                s.connect(InetSocketAddress(host, PORT), 4000)
            } catch (e: Exception) {
                start(ctx)
                throw Exception("Can't reach your $other ($host). Open VoiceDive on your $other (its screen control may have switched off) and check both are on the same Wi-Fi.")
            }
            s.soTimeout = 20_000
            val w = s.getOutputStream().bufferedWriter()
            w.write(body.toString())
            w.write("\n")
            w.flush()
            val line = BufferedReader(InputStreamReader(s.getInputStream())).readLine()
                ?: return "Sent to your $other."
            return "Your $other: " + JSONObject(line).optString("msg")
        }
    }
}
