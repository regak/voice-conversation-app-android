package com.regak.voiceorb

import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Thin HTTPS client for the wacli bridge -- a small self-hosted service on
 * the Hermes server wrapping wacli (WhatsApp CLI), since WhatsApp exposes
 * no on-device API at all (unlike SMS's content provider). This is what
 * gives the app TRUE unread counts/history/send for WhatsApp, instead of
 * query_whatsapp_unread's notification-snapshot approximation.
 *
 * Deliberate design points, all server-side (this client just calls them):
 *  - The bridge enforces its OWN rate limit (~12 sends/day, forced delay
 *    between sends) and a recipient allowlist (existing conversations
 *    only) -- ban-risk mitigation lives on the server, not just here, so
 *    it can't be bypassed by a compromised/modified APK.
 *  - Self-signed cert, pinned by exact SHA-256 public-key hash
 *    (BuildConfig.WACLI_BRIDGE_CERT_PIN) rather than CA-trusted -- this is
 *    a single point-to-point link to one known server, so pinning IS the
 *    trust model here, deliberately, not a workaround.
 *  - Short timeouts: this is a "nice to have when reachable" feature, not
 *    something that should ever hang the voice session waiting on a
 *    flaky/unreachable remote server.
 */
object WacliBridgeClient {
    private const val CONNECT_TIMEOUT_S = 5L
    private const val READ_TIMEOUT_S = 12L

    // The bridge's self-signed certificate (PUBLIC, not the private key --
    // safe to embed in app code). CertificatePinner ALONE is not enough
    // for a self-signed server: OkHttp still runs the connection through
    // the platform's default X509TrustManager FIRST, which rejects any
    // chain not signed by a recognized CA, before the pinner is ever
    // consulted -- confirmed via a real-device test where the phone's own
    // browser reached the bridge fine (proving network/TLS-at-the-socket-
    // level was never the problem) but the app's OkHttpClient failed,
    // because it had no TrustManager that actually trusts this cert. A
    // custom TrustManager built from exactly this one certificate is what
    // makes a self-signed cert work at all; CertificatePinner stays on
    // top of it purely as defense-in-depth.
    private const val BRIDGE_CERT_PEM = """
-----BEGIN CERTIFICATE-----
MIIDUjCCAjqgAwIBAgIUO3a80qRJ6duInq7ximbiHzTI8v8wDQYJKoZIhvcNAQEL
BQAwIzEhMB8GA1UEAwwYMTc5LTE5OC0yMDctMjEwLnNzbGlwLmlvMB4XDTI2MTIx
NjE4NDA0MFoXDTMxMTIxNTE4NDA0MFowIzEhMB8GA1UEAwwYMTc5LTE5OC0yMDct
MjEwLnNzbGlwLmlvMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuxtm
Kwhlfi7NrJLtf+IIwORDZLJ0Tz0Fq5/gDkGXqDJ/Y45EBfX9iTanH7q+Pxhaa78n
ULiZn8B8lwyYRmKnNWnFaEGwAX6svUroahlpUn/BmkA9AUROExVnYWYYMezC9I+4
GJBac4/T0CuodBAQVbUMa0oRGgKZnb3//i5sjm6vLJHk5nBoxf+J7O0V97csdywl
Cnqgp9wCRa9X92sQkBM4rEQnGTB9eZvmRDYIk+RyRS77gYHDdkJoIZUcgmNQVzgp
qKvvQM9289eEnUqgRuhPCwQhJ50qe2C1JIrB+KYb63zNMFOpxMfAjuPOtIYtDxB1
F9/HkKMWAeST0fbx/QIDAQABo34wfDAdBgNVHQ4EFgQUe7SGcEEsmiRL+1prjUeV
Us2GVxswHwYDVR0jBBgwFoAUe7SGcEEsmiRL+1prjUeVUs2GVxswDwYDVR0TAQH/
BAUwAwEB/zApBgNVHREEIjAgghgxNzktMTk4LTIwNy0yMTAuc3NsaXAuaW+HBLPG
z9IwDQYJKoZIhvcNAQELBQADggEBAID3iPwhNWGYwENbJOX5aqhuNSMc+1FNxrGF
zUP96GCW7X52ENaswPMvVEWgIwuJ18CzgCFlZmAJR6BQT6bN3+qC/SyyzfLWrKqY
irN3BwmcXMkKykZ9/H7tNnKMvRKTZidevlrMbtn7oz+dKf6zH9ZJ/aAQtjKCE8vM
WGg5XN7VHmmekLlxraUY77Kr5wp4ImLBGOluJ+F7DfjrWZ2Kwaje/maN72nQZa+B
dC1sRjnw88MeKNuDyQM3I46e0gjEIKESO8J+g5SKGBFN/tvztOXIamtzfZ245DFe
Z8TvCdfZGMF3c+uFyHHUUMWvQAqTwnhH1y73su6ICzCJIYYGMeo=
-----END CERTIFICATE-----
"""

    private val client: OkHttpClient? by lazy {
        val baseUrl = BuildConfig.WACLI_BRIDGE_URL
        val pin = BuildConfig.WACLI_BRIDGE_CERT_PIN
        if (baseUrl.isBlank() || pin.isBlank()) return@lazy null
        val host = runCatching { baseUrl.toHttpUrl().host }.getOrNull() ?: return@lazy null

        val cert = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(BRIDGE_CERT_PEM.trim().byteInputStream()) as java.security.cert.X509Certificate

        val keyStore = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("wacli-bridge", cert)
        }
        val trustManagerFactory = javax.net.ssl.TrustManagerFactory.getInstance(
            javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm(),
        ).apply { init(keyStore) }
        val trustManager = trustManagerFactory.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), java.security.SecureRandom())
        }

        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .certificatePinner(CertificatePinner.Builder().add(host, pin).build())
            .build()
    }

    private fun configured(): Boolean = BuildConfig.WACLI_BRIDGE_URL.isNotBlank() && BuildConfig.WACLI_BRIDGE_TOKEN.isNotBlank()

    private fun request(builder: Request.Builder): JSONObject {
        val http = client ?: return JSONObject().apply { put("error", "WhatsApp bridge is not configured on this build.") }
        val req = builder.header("Authorization", "Bearer ${BuildConfig.WACLI_BRIDGE_TOKEN}").build()
        return try {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) {
                    JSONObject().apply { put("error", "Empty response from WhatsApp bridge (HTTP ${resp.code}).") }
                } else {
                    runCatching { JSONObject(body) }.getOrElse {
                        JSONObject().apply { put("error", "Unreadable response from WhatsApp bridge.") }
                    }
                }
            }
        } catch (t: Throwable) {
            JSONObject().apply {
                put(
                    "error",
                    "Could not reach the WhatsApp bridge (${t.javaClass.simpleName}) -- the phone may be " +
                        "offline or the server unreachable right now. This feature needs network access to work.",
                )
            }
        }
    }

    /** True unread conversation list (not just active notifications) --
     *  sourced from wacli's own synced chat state on the server. */
    fun queryUnread(): JSONObject {
        if (!configured()) return JSONObject().apply { put("error", "WhatsApp bridge is not configured on this build.") }
        val url = "${BuildConfig.WACLI_BRIDGE_URL}/unread"
        return request(Request.Builder().url(url).get())
    }

    /** Recent message history for one existing conversation, resolved by
     *  name/number/JID -- same allowlist-only resolution as send(). */
    fun queryHistory(chatHint: String, limit: Int): JSONObject {
        if (!configured()) return JSONObject().apply { put("error", "WhatsApp bridge is not configured on this build.") }
        val url = "${BuildConfig.WACLI_BRIDGE_URL}/history?chat=${java.net.URLEncoder.encode(chatHint, "UTF-8")}&limit=$limit"
        return request(Request.Builder().url(url).get())
    }

    /** Sends a real WhatsApp text message -- the bridge itself enforces
     *  the daily cap, forced delay, and existing-conversation-only
     *  allowlist; this client does not duplicate that logic, it just
     *  surfaces whatever the server decides (including a 429/403
     *  rejection, which comes back as a plain "error" field). */
    fun sendMessage(to: String, message: String): JSONObject {
        if (!configured()) return JSONObject().apply { put("error", "WhatsApp bridge is not configured on this build.") }
        val url = "${BuildConfig.WACLI_BRIDGE_URL}/send"
        val payload = JSONObject().apply { put("to", to); put("message", message) }
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        return request(Request.Builder().url(url).post(body))
    }

    /** Logs a cash expense into Alexander's real financial ledger
     *  (Google Sheets "Revised Tab"), tagged "Cash Expense (Voice-Logged)"
     *  so it's distinguishable from SMS/bank-statement-sourced rows. The
     *  server appends the row and returns large_amount_flag so the model
     *  can decide whether to double-confirm before this call, or after an
     *  unusually large one -- the bridge itself never blocks a write, it
     *  only flags it; the confirmation step lives in the voice flow. */
    fun recordExpense(amount: Double, category: String, note: String): JSONObject {
        if (!configured()) return JSONObject().apply { put("error", "Expense logging bridge is not configured on this build.") }
        val url = "${BuildConfig.WACLI_BRIDGE_URL}/expense"
        val payload = JSONObject().apply { put("amount", amount); put("category", category); put("note", note) }
        val body = payload.toString().toRequestBody("application/json".toMediaType())
        return request(Request.Builder().url(url).post(body))
    }
}
