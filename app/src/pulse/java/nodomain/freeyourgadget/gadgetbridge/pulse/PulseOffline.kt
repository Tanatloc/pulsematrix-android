/*  PulseMatrix: offline copy of your server's pages and data, kept by the app itself.

    A service worker cannot do this inside the app (WebView refuses one on a server with its own
    certificate), so the app answers the dashboard's requests: from the server when it is reachable,
    and from the last saved copy when it is not. Answers from the copy carry "x-pulse-offline: <saved at>",
    the same signal the service worker gives in a browser, so the page shows that you are offline.

    This file is part of a modified version of Gadgetbridge, licensed under the
    GNU Affero General Public License v3 or later. */
package nodomain.freeyourgadget.gadgetbridge.pulse

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PulseOffline(context: Context) {
    private val net = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
    private val dir = File(context.filesDir, "pulse-offline").apply { mkdirs() }

    /** Until when the server counts as unreachable: requests then get the copy at once (and still try the network). */
    @Volatile private var downUntil = 0L
    /** When the server last answered: a server that answers is only slow, so it gets the time it needs. */
    @Volatile private var lastAnswer = 0L

    /** Called with true/false whenever the server becomes reachable or unreachable. */
    @Volatile var onServerState: ((Boolean) -> Unit)? = null
    @Volatile private var lastState: Boolean? = null
    /** Called with the key of a saved answer that turned out to be out of date (the page redraws with the new one). */
    @Volatile var onFresh: ((String) -> Unit)? = null
    /** When the page last changed something (POST, PUT, …): right after that, ask the server first. */
    @Volatile private var lastWrite = 0L

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** null = let WebView load it itself (not ours, not a GET, or never worth a copy). */
    fun intercept(req: WebResourceRequest, server: String, userAgent: String): WebResourceResponse? {
        val url = req.url
        val base = Uri.parse(server)
        if (url.host != base.host || url.scheme != base.scheme || url.port != base.port) return null
        if (req.method != "GET") { lastWrite = System.currentTimeMillis(); return null }
        val path = url.path ?: "/"
        val pathQuery = path + (url.query?.let { "?$it" } ?: "")
        val key: String = when {
            req.isForMainFrame -> "/"  // every page is the same app shell
            path.startsWith("/api/") -> if (pathQuery == LIVE_CHECK || NO_COPY.any { pathQuery.startsWith(it) }) {
                // live checks go to the server, but not into a connection that is known to be dead
                return if (knownDown()) offlineAnswer() else null
            } else pathQuery
            path.startsWith("/static/") || path == "/manifest.webmanifest" -> pathQuery
            else -> return null  // map tiles, sw.js, …
        }

        val copy = read(key)
        // known to be unreachable and nothing saved: say so at once (the network is still tried for the next time)
        val known = knownDown()
        // data you have seen before shows at once and is checked in the background ("stale while revalidate");
        // not right after a change you made, and not when the page asks for the newest (x-pulse-fresh)
        val now = System.currentTimeMillis()
        val wantsFresh = req.requestHeaders.keys.any { it.equals("x-pulse-fresh", ignoreCase = true) }
        val instant = copy != null && path.startsWith("/api/") && !wantsFresh && now - lastWrite > 15_000
        if (instant && !known && now - copy!!.savedAt < 10_000) return copy.response(null)  // fetched a moment ago
        val call = client.newCall(build(req, userAgent))
        val done = CountDownLatch(1)
        var fresh: Fetched? = null
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                down()
                done.countDown()
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        r.headers("Set-Cookie").forEach { CookieManager.getInstance().setCookie(url.toString(), it) }
                        val body = r.body?.bytes() ?: ByteArray(0)
                        val f = Fetched(r.code, r.message.ifBlank { "OK" }, r.header("Content-Type") ?: guessType(path),
                            r.header("Cache-Control"), body, System.currentTimeMillis())
                        if (r.isSuccessful) write(key, f)
                        if (instant && r.isSuccessful && !body.contentEquals(copy!!.body)) onFresh?.invoke(key)
                        fresh = f
                        if (r.code in 502..504) down() else up()  // the proxy answers, PulseMatrix itself is down
                    }
                } catch (e: Exception) {
                    LOG.debug("PulseMatrix offline: reading {} failed", key, e)
                    down()
                } finally {
                    done.countDown()
                }
            }
        })

        if (instant && !known) return copy!!.response(null)
        val wait = when {
            copy == null -> if (known) 0L else NO_COPY_WAIT
            known -> 0L
            req.isForMainFrame || path.startsWith("/static/") -> STATIC_WAIT
            System.currentTimeMillis() - lastAnswer < 30_000 -> NO_COPY_WAIT
            else -> GRACE
        }
        if (wait > 0) done.await(wait, TimeUnit.MILLISECONDS)
        fresh?.let { f ->
            // a fresh answer, or an error from a reachable server (401: sign in) — never mask those with a copy
            if (f.status < 500 || copy == null) return f.response(null)
        }
        if (copy != null) return copy.response(copy.savedAt)
        return if (path.startsWith("/api/")) {
            offlineAnswer()
        } else if (req.isForMainFrame) {
            Fetched(200, "OK", "text/html; charset=utf-8", "no-store", offlinePage(server).toByteArray(), 0).response(null)
        } else {
            Fetched(503, "Offline", "text/plain", "no-store", "Offline".toByteArray(), 0).response(null)
        }
    }

    /** No network at all (airplane mode), or the server failed a moment ago. */
    private fun knownDown(): Boolean {
        if (System.currentTimeMillis() < downUntil) return true
        if (!hasRealNetwork()) { down(); return true }
        return false
    }

    /** A VPN that stays "connected" in airplane mode has no network under it: only a non-VPN network counts. */
    @Suppress("DEPRECATION")
    private fun hasRealNetwork(): Boolean = try {
        net.allNetworks.any { n ->
            val c = net.getNetworkCapabilities(n) ?: return@any false
            c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
        }
    } catch (e: Exception) {
        true
    }

    private fun offlineAnswer() =
        Fetched(503, "Offline", "application/json", "no-store", """{"detail":"offline"}""".toByteArray(), 0).response(null)

    private fun build(req: WebResourceRequest, userAgent: String): Request {
        val b = Request.Builder().url(req.url.toString()).get()
        for ((k, v) in req.requestHeaders) {
            if (k.lowercase() in DROP_HEADERS) continue
            b.header(k, v)
        }
        b.header("User-Agent", userAgent)
        CookieManager.getInstance().getCookie(req.url.toString())?.let { b.header("Cookie", it) }
        return b.build()
    }

    private fun up() {
        downUntil = 0
        lastAnswer = System.currentTimeMillis()
        if (lastState != true) { lastState = true; onServerState?.invoke(true) }
    }

    private fun down() {
        lastAnswer = 0
        downUntil = System.currentTimeMillis() + 15_000
        if (lastState != false) { lastState = false; onServerState?.invoke(false) }
    }

    private fun file(key: String) = File(dir, sha1(key))

    private fun read(key: String): Fetched? = try {
        val f = file(key)
        val meta = File(f.path + ".json")
        if (!f.exists() || !meta.exists()) null else {
            val m = JSONObject(meta.readText())
            Fetched(200, "OK", m.getString("type"), m.optString("cache").ifBlank { null }, f.readBytes(), m.getLong("saved"))
        }
    } catch (e: Exception) {
        null
    }

    private fun write(key: String, f: Fetched) {
        try {
            val dst = file(key)
            val tmp = File(dst.path + ".tmp")
            tmp.writeBytes(f.body)
            File(dst.path + ".json").writeText(JSONObject().put("type", f.type).put("cache", f.cache ?: "").put("saved", f.savedAt).put("key", key).toString())
            tmp.renameTo(dst)
        } catch (e: Exception) {
            LOG.debug("PulseMatrix offline: saving {} failed", key, e)
        }
    }

    private class Fetched(val status: Int, val reason: String, val type: String, val cache: String?, val body: ByteArray, val savedAt: Long) {
        fun response(offlineSince: Long?): WebResourceResponse {
            val mime = type.substringBefore(';').trim().ifBlank { "application/octet-stream" }
            val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)?.trim()
            val headers = mutableMapOf("Content-Type" to type)
            if (offlineSince != null) {
                headers["x-pulse-offline"] = offlineSince.toString()
                headers["Cache-Control"] = "no-store"
            } else if (cache != null) {
                headers["Cache-Control"] = cache
            }
            return WebResourceResponse(mime, charset, status, reason, headers, ByteArrayInputStream(body))
        }
    }

    private fun offlinePage(server: String) = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>PulseMatrix</title>
<style>body{margin:0;min-height:100vh;display:grid;place-items:center;background:#050506;color:#f4f4f2;font:15px/1.5 system-ui,sans-serif}
main{max-width:320px;padding:24px;text-align:center}h1{font-size:20px;font-weight:600;margin:0 0 8px}
p{color:#9a9aa0;margin:0 0 20px}.dot{display:inline-block;width:8px;height:8px;border-radius:50%;background:#ff3b4f;margin-right:8px}
button{font:inherit;font-weight:600;background:#f4f4f2;color:#050506;border:0;border-radius:999px;padding:10px 22px}</style></head>
<body><main><h1><span class="dot"></span>Not connected</h1>
<p>PulseMatrix can't reach your server (${Uri.parse(server).host ?: server}) and has no saved copy yet. Once you've opened it with a connection, your data stays available offline.</p>
<button onclick="location.reload()">Try again</button></main></body></html>"""

    companion object {
        private val LOG = LoggerFactory.getLogger(PulseOffline::class.java)
        /** Same list as the service worker: sign-in, settings and live checks always go to the server. */
        private val NO_COPY = listOf("/api/auth", "/api/upload", "/api/settings", "/api/hevy", "/api/macromatrix",
            "/api/status", "/api/sync", "/api/strava", "/api/export")
        private const val LIVE_CHECK = "/api/activities?limit=1"  // exactly: limit=100 is the list, which is worth a copy
        private val DROP_HEADERS = setOf("accept-encoding", "cookie", "user-agent", "if-none-match", "if-modified-since", "range", "host", "connection", "x-pulse-fresh")
        private const val GRACE = 2_500L       // ms the server gets when there is a saved copy of data
        private const val STATIC_WAIT = 1_500L // the app's own files: a copy is almost always current
        private const val NO_COPY_WAIT = 15_000L

        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true).build()
        }

        private fun sha1(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        private fun guessType(path: String) = when {
            path.endsWith(".js") -> "text/javascript"
            path.endsWith(".css") -> "text/css"
            path.endsWith(".svg") -> "image/svg+xml"
            path.endsWith(".png") -> "image/png"
            path.startsWith("/api/") -> "application/json"
            else -> "text/html; charset=utf-8"
        }
    }
}
