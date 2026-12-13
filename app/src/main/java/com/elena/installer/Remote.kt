package com.elena.installer

import android.content.Context
import android.net.Uri
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** A device paired in Shadow Explorer. [addrs] are "host:port" strings. */
data class Peer(val id: String, val name: String, val token: String, val fp: String, val addrs: List<String>)

/** An app installed on the other device (name and version as that device lists it). */
data class DevApp(val name: String, val pkg: String, val version: String)

class RemoteError(msg: String, val status: Int = 0) : IOException(msg)

/**
 * Talks to a paired device the way Shadow Explorer does: HTTPS to its Shadow Explorer server, pinning the
 * certificate that was exchanged when pairing, and sending the pairing token. The list of paired devices
 * is read from Shadow Explorer itself (same signing key only), so nothing has to be paired again.
 */
object Remote {
    private const val PEERS_URI = "content://com.elena.explorer.peers/peers"
    private const val DEFAULT_PORT = 8443

    private val clients = ConcurrentHashMap<String, OkHttpClient>()
    private val lastGood = ConcurrentHashMap<String, String>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "elena-net").apply { isDaemon = true } }

    /** Blocking. Throws [RemoteError] with a message for the user when Shadow Explorer cannot be read. */
    fun loadPeers(ctx: Context): List<Peer> {
        val cur = try {
            ctx.contentResolver.query(Uri.parse(PEERS_URI), null, null, null, null)
        } catch (e: SecurityException) {
            throw RemoteError("Shadow Explorer did not allow Elena Installer to read the paired devices. Update both apps and try again.")
        } catch (e: Exception) {
            null
        } ?: throw RemoteError("Shadow Explorer is not installed on this phone, so there are no paired devices to show.")
        cur.use { c ->
            if (!c.moveToFirst()) return emptyList()
            val arr = JSONArray(c.getString(0))
            return (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                val a = o.optJSONArray("a") ?: JSONArray()
                Peer(
                    o.getString("id"), o.getString("n"), o.getString("t"), o.getString("f"),
                    (0 until a.length()).map { i -> a.getString(i) },
                )
            }
        }
    }

    private class PinTrust(private val fp: String) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
            throw CertificateException("client auth not supported")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
            val c = chain?.firstOrNull() ?: throw CertificateException("empty certificate chain")
            val d = MessageDigest.getInstance("SHA-256").digest(c.encoded)
            val hex = d.joinToString("") { "%02x".format(it) }
            if (!hex.equals(fp, ignoreCase = true)) throw CertificateException("Certificate does not match the paired device")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private fun clientFor(p: Peer): OkHttpClient = clients.getOrPut(p.id + ":" + p.fp) {
        val tm = PinTrust(p.fp)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(tm), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .build()
    }

    private fun split(hp: String): Pair<String, Int> {
        val i = hp.lastIndexOf(':')
        if (i < 0) return Pair(hp, DEFAULT_PORT)
        return Pair(hp.substring(0, i), hp.substring(i + 1).toIntOrNull() ?: DEFAULT_PORT)
    }

    private fun url(hp: String, ep: String, params: List<Pair<String, String>>): HttpUrl {
        val (h, port) = split(hp)
        val b = HttpUrl.Builder().scheme("https").host(h).port(port).addPathSegments("api/$ep")
        for ((k, v) in params) b.addQueryParameter(k, v)
        return b.build()
    }

    private fun ping(p: Peer, hp: String): String {
        val client = clientFor(p).newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS).build()
        val req = Request.Builder().url(url(hp, "info", emptyList())).header("X-Token", p.token).build()
        client.newCall(req).execute().use { r ->
            if (r.code == 401) throw RemoteError("Access denied: pair ${p.name} again in Shadow Explorer", 401)
            if (!r.isSuccessful) throw RemoteError("HTTP ${r.code}", r.code)
        }
        return hp
    }

    /** Finds a working address (all tried at once) and remembers it. */
    private fun base(p: Peer, force: Boolean = false): String {
        if (!force) lastGood[p.id]?.let { return it }
        if (p.addrs.isEmpty()) throw RemoteError("${p.name} has no known address. Open Shadow Explorer once to find it.")
        val tasks = p.addrs.map { a -> Callable { ping(p, a) } }
        val hp = try {
            pool.invokeAny(tasks)
        } catch (e: ExecutionException) {
            val c = e.cause
            if (c is RemoteError && c.status == 401) throw c
            throw RemoteError("Cannot reach ${p.name} (${c?.message ?: "no answer"}). Same Wi-Fi, and its Shadow Explorer running?")
        }
        lastGood[p.id] = hp
        return hp
    }

    private fun exec(
        p: Peer,
        method: String,
        ep: String,
        params: List<Pair<String, String>> = emptyList(),
        body: RequestBody? = null,
        retry: Boolean = true,
    ): Response {
        try {
            val rb = body ?: if (method == "GET") null else ByteArray(0).toRequestBody()
            val req = Request.Builder().url(url(base(p), ep, params)).header("X-Token", p.token).method(method, rb).build()
            val r = clientFor(p).newCall(req).execute()
            if (!r.isSuccessful) {
                val code = r.code
                val txt = try {
                    r.body?.string().orEmpty()
                } catch (e: Exception) {
                    ""
                }
                r.close()
                val m = try {
                    JSONObject(txt).optString("error", "HTTP $code")
                } catch (e: Exception) {
                    "HTTP $code"
                }
                if (code == 401) throw RemoteError("Access denied: pair ${p.name} again in Shadow Explorer", 401)
                throw RemoteError(m, code)
            }
            return r
        } catch (e: RemoteError) {
            throw e
        } catch (e: IOException) {
            lastGood.remove(p.id)
            if (retry && body == null) return exec(p, method, ep, params, body, false)
            throw RemoteError("Connection failed: ${e.message}")
        }
    }

    private fun json(r: Response): JSONObject = r.use { JSONObject(it.body?.string() ?: "{}") }

    fun info(p: Peer): JSONObject = json(exec(p, "GET", "info"))

    /** {platform, apps:[{n,p,v,s}], canInstall}. */
    fun apps(p: Peer): JSONObject = try {
        json(exec(p, "GET", "apps"))
    } catch (e: RemoteError) {
        if (e.status == 404) throw RemoteError("Update Shadow Explorer on ${p.name} first: it does not know the apps list yet", 404)
        throw e
    }

    fun installStatus(p: Peer, pkg: String): JSONObject = json(exec(p, "GET", "install-status", listOf("pkg" to pkg)))

    fun launch(p: Peer, pkg: String) {
        exec(p, "POST", "launch", listOf("pkg" to pkg)).close()
    }

    /** Sends an installer file to the device; the device decides what to do with it. */
    fun pushInstall(p: Peer, file: File, params: List<Pair<String, String>>, onProgress: (Float) -> Unit) {
        val total = file.length()
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = total
            override fun writeTo(sink: BufferedSink) {
                file.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (total > 0 && now - last > 150) {
                            last = now
                            onProgress((done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        exec(p, "PUT", "install", params, body, retry = false).close()
    }
}
