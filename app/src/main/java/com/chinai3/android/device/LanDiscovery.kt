package com.chinai3.android.device

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 局域网发现 / 互发消息（与桌面版同一套协议）.
 *
 * 协议刻意做得很小，两个进程都没有依赖：
 *
 *   UDP :47823   {"t":"chinai3?","v":1}            → 询问"谁是 ChinAI3"
 *                {"t":"chinai3!","v":1,"id":..,"name":..,"platform":..,"port":..}
 *   HTTP          GET  /lan/info                    → 本机身份
 *                 POST /lan/message {"password","text","from"} → 投递
 *
 * 密码是**对方的**密码：本机保存"给某台设备发送时用的密码"（配对），
 * AI 只能发给已配对的设备，永远看不到密码本身。
 */
object LanDiscovery {

    private const val TAG = "LanDiscovery"
    const val UDP_PORT = 47823
    const val HTTP_PORT = 8732

    data class Peer(
        val id: String,
        val name: String,
        val host: String,
        val platform: String,
        val port: Int,
    )

    @Volatile private var responder: DatagramSocket? = null
    @Volatile private var selfId: String = ""
    private val seen = ConcurrentHashMap<String, Peer>()

    private val prefs: android.content.SharedPreferences? = null

    fun start(ctx: Context) {
        if (responder != null) return
        val p = ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
        selfId = p.getString("lan_id", null) ?: UUID.randomUUID().toString().also {
            p.edit().putString("lan_id", it).apply()
        }
        Thread {
            runCatching {
                val sock = DatagramSocket(UDP_PORT).apply { broadcast = true }
                responder = sock
                val buf = ByteArray(2048)
                while (true) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val o = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    if (o.optString("t") != "chinai3?") continue
                    val reply = JSONObject()
                        .put("t", "chinai3!")
                        .put("v", 1)
                        .put("id", selfId)
                        .put("name", deviceName())
                        .put("platform", "android")
                        .put("port", HTTP_PORT)
                        .toString().toByteArray()
                    sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                }
            }.onFailure { Log.w(TAG, "responder stopped", it) }
        }.apply { isDaemon = true; name = "lan-responder" }.start()
    }

    private fun deviceName(): String =
        (Build.MODEL ?: "Android").ifBlank { "Android" }

    /** 广播一次，收集 1.5 秒内的应答。 */
    fun scan(timeoutMs: Int = 1500): List<Peer> {
        seen.clear()
        val ask = """{"t":"chinai3?","v":1}""".toByteArray()
        val targets = buildList {
            add(InetAddress.getByName("255.255.255.255"))
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                    ni.interfaceAddresses.forEach { ia ->
                        ia.broadcast?.let { add(it) }
                    }
                }
            }
        }
        val sock = runCatching { DatagramSocket().apply { broadcast = true } }.getOrNull()
            ?: return emptyList()
        sock.soTimeout = 300
        targets.forEach { addr ->
            runCatching { sock.send(DatagramPacket(ask, ask.size, addr, UDP_PORT)) }
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(2048)
        while (System.currentTimeMillis() < deadline) {
            val pkt = DatagramPacket(buf, buf.size)
            val ok = runCatching { sock.receive(pkt); true }.getOrDefault(false)
            if (!ok) continue
            val o = runCatching {
                JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
            }.getOrNull() ?: continue
            if (o.optString("t") != "chinai3!") continue
            val id = o.optString("id")
            if (id.isBlank() || id == selfId) continue
            seen[id] = Peer(
                id = id,
                name = o.optString("name", "Aaim"),
                host = pkt.address.hostAddress.orEmpty(),
                platform = o.optString("platform", "?"),
                port = o.optInt("port", HTTP_PORT),
            )
        }
        runCatching { sock.close() }
        return seen.values.sortedBy { it.name }
    }

    // ------------------------------------------------------------- pairing

    /** host -> 密码（对方设备的密码）。 */
    fun paired(ctx: Context, host: String): String? =
        ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE)
            .getString("lan_pw_" + host, null)

    fun pair(ctx: Context, host: String, password: String) {
        ctx.getSharedPreferences("chinai3", Context.MODE_PRIVATE).edit()
            .putString("lan_pw_" + host, password).apply()
    }

    /** @return null=成功，否则是错误文案 */
    fun send(host: String, port: Int, password: String, text: String, from: String): String? =
        try {
            val conn = (java.net.URL("http://$host:$port/lan/message").openConnection()
                as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 8000
                setRequestProperty("Content-Type", "application/json")
            }
            val body = JSONObject()
                .put("password", password)
                .put("text", text)
                .put("from", from)
                .toString()
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code in 200..299) null else "HTTP $code（密码不对？）"
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}: ${t.message}"
        }

    fun selfName(ctx: Context): String = deviceName()
    fun selfIdValue(): String = selfId
}
