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

    private val client: OkHttpClient? by lazy {
        val baseUrl = BuildConfig.WACLI_BRIDGE_URL
        val pin = BuildConfig.WACLI_BRIDGE_CERT_PIN
        if (baseUrl.isBlank() || pin.isBlank()) return@lazy null
        val host = runCatching { baseUrl.toHttpUrl().host }.getOrNull() ?: return@lazy null
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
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
}
