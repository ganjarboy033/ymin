package io.ymusic.android.potoken

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

/** The WebView's BotGuard run failed: the page, YouTube's answer or the minter. */
class PoTokenException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * PO tokens from a real Chromium BotGuard run (a WebView), ported from ytx-main-v2. The engine's
 * own minter lives in player.js; this one only backs the Kotlin-side requests (downloads) when the
 * engine's fails. One live WebView at a time, renewed before its integrity token expires.
 */
class WebViewPoTokenSource(context: Context) {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var session: PoTokenSession? = null

    /** A token bound to [videoId]. Throws [PoTokenException] when the WebView cannot make one. */
    suspend fun mint(videoId: String): String = mutex.withLock {
        if (!VIDEO_ID.matches(videoId)) throw PoTokenException("not a video id")
        try {
            liveSession().generate(videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A stale or broken WebView: one retry on a fresh one.
            Log.w(TAG, "PO token mint failed, retrying on a new WebView: ${e.message}")
            dropSession()
            liveSession().generate(videoId)
        }
    }

    private suspend fun liveSession(): PoTokenSession {
        session?.takeIf { !it.isExpired }?.let { return it }
        dropSession()
        return PoTokenSession.create(appContext).also { session = it }
    }

    private suspend fun dropSession() {
        val old = session ?: return
        session = null
        withContext(Dispatchers.Main) { old.close() }
    }

    private companion object {
        const val TAG = "WebViewPoToken"
        val VIDEO_ID = Regex("[A-Za-z0-9_-]{6,20}")
    }
}

/** Public in bytecode on purpose: WebView reaches its @JavascriptInterface methods by reflection. */
internal class PoTokenSession private constructor(
    context: Context,
    private val initContinuation: Continuation<PoTokenSession>,
) {
    private val webView = WebView(context)
    private val scope = MainScope()
    private val pending = HashMap<String, Continuation<String>>()
    private val initFinished = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private var expiresAt: Instant = Instant.MIN

    private val exceptionHandler = CoroutineExceptionHandler { _, t -> failInit(t) }

    val isExpired: Boolean get() = Instant.now().isAfter(expiresAt)

    init {
        with(webView.settings) {
            javaScriptEnabled = true
            userAgentString = USER_AGENT
            blockNetworkLoads = true
        }
        webView.addJavascriptInterface(this, JS_INTERFACE)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                if (m.message().contains("Uncaught")) {
                    val broken = PoTokenException("WebView script failed: ${m.message()} (${m.lineNumber()})")
                    failInit(broken)
                    failAllPending(broken)
                }
                return super.onConsoleMessage(m)
            }
        }
    }

    private fun start() {
        val page = PO_TOKEN_HTML.replaceFirst("</script>", "\n$JS_INTERFACE.downloadAndRunBotguard()</script>")
        webView.loadDataWithBaseURL("https://www.youtube.com", page, "text/html", "utf-8", null)
    }

    @JavascriptInterface
    fun downloadAndRunBotguard() {
        serviceRequest("https://www.youtube.com/api/jnn/v1/Create", "[ \"$REQUEST_KEY\" ]") { body ->
            val challenge = parseChallengeData(body)
            webView.evaluateJavascript(
                """try {
                    data = $challenge
                    runBotGuard(data).then(function (result) {
                        this.webPoSignalOutput = result.webPoSignalOutput
                        $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                    }, function (error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
                null,
            )
        }
    }

    @JavascriptInterface
    fun onJsInitializationError(error: String) {
        failInit(PoTokenException("BotGuard script error: ${error.lineSequence().firstOrNull().orEmpty()}"))
    }

    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        serviceRequest(
            "https://www.youtube.com/api/jnn/v1/GenerateIT",
            "[ \"$REQUEST_KEY\", \"$botguardResponse\" ]",
        ) { body ->
            val (integrityToken, lifetimeSeconds) = try {
                parseIntegrityTokenData(body)
            } catch (e: Exception) {
                failInit(PoTokenException("unreadable integrity token", e))
                return@serviceRequest
            }
            // Renew ten minutes before YouTube would stop honouring it.
            expiresAt = Instant.now().plusSeconds(lifetimeSeconds - RENEW_MARGIN_SECONDS)
            webView.evaluateJavascript(
                """try {
                    this.integrityToken = $integrityToken
                    createPoTokenMinter(webPoSignalOutput, integrityToken).then(function() {
                        $JS_INTERFACE.onMinterCreated()
                    }).catch(function(error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + (error.stack || ''))
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
                null,
            )
        }
    }

    @JavascriptInterface
    fun onMinterCreated() {
        if (initFinished.compareAndSet(false, true)) initContinuation.resume(this)
    }

    /** Must be called on the main thread. [identifier] is already checked to be a plain video id. */
    suspend fun generate(identifier: String): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            synchronized(pending) { pending[identifier] = cont }
            webView.evaluateJavascript(
                """try {
                    identifier = "$identifier"
                    u8Identifier = ${newUint8Array(identifier.toByteArray(Charsets.UTF_8))}
                    obtainPoToken(u8Identifier).then(function(poTokenU8) {
                        poTokenU8String = poTokenU8.join(",")
                        $JS_INTERFACE.onObtainPoTokenResult(identifier, poTokenU8String)
                    }).catch(function(error) {
                        $JS_INTERFACE.onObtainPoTokenError(identifier, error + "\n" + (error.stack || ''))
                    })
                } catch (error) {
                    $JS_INTERFACE.onObtainPoTokenError(identifier, error + "\n" + error.stack)
                }""",
                null,
            )
            cont.invokeOnCancellation { synchronized(pending) { pending.remove(identifier) } }
        }
    }

    @JavascriptInterface
    fun onObtainPoTokenError(identifier: String, error: String) {
        val message = error.lineSequence().firstOrNull().orEmpty()
        popPending(identifier)?.resumeWithException(PoTokenException("mint failed: $message"))
    }

    @JavascriptInterface
    fun onObtainPoTokenResult(identifier: String, poTokenU8: String) {
        val token = try {
            val bytes = poTokenU8.split(",").filter { it.isNotBlank() }.map { it.trim().toInt().toByte() }.toByteArray()
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        } catch (e: Exception) {
            popPending(identifier)?.resumeWithException(PoTokenException("unreadable token", e))
            return
        }
        popPending(identifier)?.resume(token)
    }

    private fun popPending(identifier: String): Continuation<String>? =
        synchronized(pending) { pending.remove(identifier) }

    private fun failAllPending(error: Throwable) {
        val all = synchronized(pending) { pending.values.toList().also { pending.clear() } }
        all.forEach { it.resumeWithException(error) }
    }

    /** A POST to the BotGuard service; [onBody] runs with the 200 response body. */
    private fun serviceRequest(url: String, data: String, onBody: (String) -> Unit) {
        scope.launch(exceptionHandler) {
            val body = withContext(Dispatchers.IO) { post(url, data) }
            onBody(body)
        }
    }

    private fun post(url: String, data: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.doOutput = true
            mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json",
                "Content-Type" to "application/json+protobuf",
                "x-goog-api-key" to GOOGLE_API_KEY,
                "x-user-agent" to "grpc-web-javascript/0.1",
            ).forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(data.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) throw PoTokenException("BotGuard service answered ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun failInit(error: Throwable) {
        close()
        if (initFinished.compareAndSet(false, true)) initContinuation.resumeWithException(error)
    }

    /** Safe to call twice, from any thread. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        val teardown = Runnable {
            webView.loadUrl("about:blank")
            webView.onPause()
            webView.removeAllViews()
            webView.destroy()
        }
        // The JavaScript bridge calls in on its own thread; WebView only accepts the main one.
        if (Looper.myLooper() == Looper.getMainLooper()) teardown.run() else Handler(Looper.getMainLooper()).post(teardown)
    }

    companion object {
        private const val JS_INTERFACE = "PoTokenWebView"
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val HTTP_TIMEOUT_MS = 20_000
        private const val INIT_TIMEOUT_MS = 30_000L
        private const val RENEW_MARGIN_SECONDS = 600L

        suspend fun create(context: Context): PoTokenSession = withContext(Dispatchers.Main) {
            try {
                withTimeout(INIT_TIMEOUT_MS) {
                    suspendCancellableCoroutine { cont ->
                        val session = PoTokenSession(context, cont)
                        cont.invokeOnCancellation { session.close() }
                        session.start()
                    }
                }
            } catch (e: TimeoutCancellationException) {
                throw PoTokenException("BotGuard did not finish in ${INIT_TIMEOUT_MS / 1000}s", e)
            }
        }
    }
}

// --- BotGuard payload helpers (ported from ytx-main-v2 JavaScriptUtil.kt) ---

/** The Create answer, rewritten as the object `runBotGuard` in the page expects, as JSON text. */
private fun parseChallengeData(raw: String): String {
    val scrambled = JSONArray(raw)
    val challenge = if (scrambled.length() > 1 && scrambled.optString(1).isNotEmpty()) {
        JSONArray(descramble(scrambled.getString(1)))
    } else {
        scrambled.getJSONArray(0)
    }
    fun firstString(index: Int): Any? {
        val arr = challenge.optJSONArray(index) ?: return JSONObject.NULL
        for (i in 0 until arr.length()) if (arr.get(i) is String) return arr.getString(i)
        return JSONObject.NULL
    }
    val interpreter = JSONObject()
        .put("privateDoNotAccessOrElseSafeScriptWrappedValue", firstString(1))
        .put("privateDoNotAccessOrElseTrustedResourceUrlWrappedValue", firstString(2))
    return JSONObject()
        .put("messageId", challenge.getString(0))
        .put("interpreterJavascript", interpreter)
        .put("interpreterHash", challenge.getString(3))
        .put("program", challenge.getString(4))
        .put("globalName", challenge.getString(5))
        .put("clientExperimentsStateBlob", challenge.getString(7))
        .toString()
}

/** The GenerateIT answer: the integrity token as a JS `Uint8Array` literal, and its lifetime in seconds. */
private fun parseIntegrityTokenData(raw: String): Pair<String, Long> {
    val data = JSONArray(raw)
    return newUint8Array(base64ToBytes(data.getString(0))) to data.getLong(1)
}

private fun descramble(scrambled: String): String {
    val bytes = base64ToBytes(scrambled)
    return String(ByteArray(bytes.size) { (bytes[it] + 97).toByte() }, Charsets.UTF_8)
}

private fun newUint8Array(contents: ByteArray): String =
    contents.joinToString(",", "new Uint8Array([", "])") { (it.toInt() and 0xFF).toString() }

private fun base64ToBytes(base64: String): ByteArray =
    Base64.decode(base64.replace('-', '+').replace('_', '/').replace('.', '='), Base64.DEFAULT)
