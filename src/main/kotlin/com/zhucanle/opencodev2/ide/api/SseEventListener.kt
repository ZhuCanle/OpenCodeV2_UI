package com.zhucanle.opencodev2.ide.api

import com.zhucanle.opencodev2.ide.api.models.OpenCodeEvent
import com.zhucanle.opencodev2.ide.api.models.OpenCodeEventDeserializer
import com.zhucanle.opencodev2.ide.util.WorkspacePaths
import com.zhucanle.opencodev2.ide.util.ServerAuth
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.Logger
import okhttp3.*
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Raised when the `/api/event` handshake is rejected with HTTP 401/403.
 *
 * It is a distinct type so the caller can surface an actionable "check the server password"
 * message instead of treating it as a generic transient connection failure.
 */
class SseAuthException(val statusCode: Int) : IOException("SSE handshake rejected with HTTP $statusCode")

/**
 * SSE (Server-Sent Events) listener for OpenCode server.
 */
class SseEventListener(
    private val baseUrl: String,
    private val projectPath: String,
    private val onEvent: (OpenCodeEvent) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onConnected: () -> Unit = {},
    private val onDisconnected: () -> Unit = {},
    private val username: String? = null,
    private val password: String? = null,
    transport: Call.Factory? = null,
    private val local: Boolean = false
) {
    private val logger = Logger.getInstance(SseEventListener::class.java)

    companion object {

        private val frameGson = GsonBuilder()
            .registerTypeAdapter(OpenCodeEvent::class.java, OpenCodeEventDeserializer())
            .create()

        /**
         * Decodes a single `/api/event` frame payload (the text after `data:`) into an
         * [OpenCodeEvent], or null when it is not a parseable event object.
         *
         * The v2 wire format sends a **raw JSON object** on the `data:` line (see the wire-format
         * doc); there is no `event:` line and the payload is not double-encoded.
         */
        fun decodeFrame(payload: String): OpenCodeEvent? {
            return try {
                frameGson.fromJson(payload, OpenCodeEvent::class.java)
            } catch (_: Exception) {
                null
            }
        }

        /** [decodeFrame] for an already parsed frame, so a frame is parsed only once. */
        internal fun decodeFrame(frame: JsonElement?): OpenCodeEvent? =
            if (frame == null) {
                null
            } else {
                try {
                    frameGson.fromJson(frame, OpenCodeEvent::class.java)
                } catch (_: Exception) {
                    null
                }
            }

        /** Parses a raw `data:` payload, or null when it is not valid JSON. */
        internal fun parseFrame(payload: String): JsonElement? = try {
            JsonParser.parseString(payload)
        } catch (_: Exception) {
            null
        }

        /**
         * True when the frame belongs to [directory].
         *
         * The server does **not** filter `/api/event` by its `directory` query parameter: every
         * subscriber receives every directory's events, each tagged with `location.directory`.
         * Frames without a usable location are kept — they cannot be attributed, and the decoder
         * already drops the ones the plugin does not handle.
         */
        internal fun isScopedTo(payload: String, directory: String): Boolean =
            isScopedTo(parseFrame(payload), directory)

        /** [isScopedTo] for an already parsed frame. */
        internal fun isScopedTo(frame: JsonElement?, directory: String, local: Boolean = false): Boolean {
            val locationDirectory = try {
                if (frame == null || !frame.isJsonObject) return true
                val location = frame.asJsonObject.get("location")
                if (location == null || !location.isJsonObject) return true
                val dir = location.asJsonObject.get("directory")
                if (dir == null || !dir.isJsonPrimitive) return true
                dir.asString.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                return true
            } ?: return true
            return WorkspacePaths.sameServiceDirectory(locationDirectory, directory, local)
        }
    }

    private val client = transport ?: OkHttpClient.Builder()
        .proxy(java.net.Proxy.NO_PROXY)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .apply {
            // Attach Basic auth whenever a password is known, regardless of whether the caller also
            // set a username: the local path only resolves a password from service discovery, so a
            // null username must not silently downgrade the handshake to anonymous (HTTP 401).
            if (password != null) {
                val user = username ?: ServerAuth.DEFAULT_USERNAME
                addInterceptor { chain ->
                    val request = chain.request().newBuilder()
                        .header("Authorization", Credentials.basic(user, password))
                        .build()
                    chain.proceed(request)
                }
            }
        }
        .build()

    private var call: Call? = null

    @Synchronized
    fun connect() {
        if (call != null) return
        val encodedPath = java.net.URLEncoder.encode(projectPath, "UTF-8")
        val url = "$baseUrl/api/event?directory=$encodedPath"

        logger.info("[SSE] Connecting")
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-cache")
            .build()

        call = client.newCall(request)
        call?.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (call.isCanceled()) return
                logger.warn("[SSE] Connection failure")
                onError(e)
                onDisconnected()
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    // Cancellation may happen while the handshake is in flight.
                    if (call.isCanceled()) return
                    val media = response.body?.contentType()
                    if (response.code != 200 || media?.type != "text" || media.subtype != "event-stream") {
                        logger.warn("[SSE] Handshake failed: HTTP ${response.code}")
                        onError(handshakeError(response.code))
                        onDisconnected()
                        return
                    }

                    try {
                        onConnected()
                        logger.info("[SSE] Connection established")
                        val source = response.body?.source() ?: return
                        while (!call.isCanceled() && !source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            if (line.startsWith("data:")) {
                                val json = line.substring(5).trim()
                                if (json.isNotEmpty()) parseAndDispatchEvent(json)
                            }
                        }
                    } catch (e: Exception) {
                        if (!call.isCanceled()) logger.warn("[SSE] Stream interrupted")
                    } finally {
                        onDisconnected()
                    }
                }
            }
        })
    }

    private fun parseAndDispatchEvent(json: String) {
        try {
            // Parse once: the scope check and the decoder used to parse the same frame separately.
            val frame = parseFrame(json)
            if (!isScopedTo(frame, projectPath, local)) {
                logger.debug("[SSE] Ignoring event from another directory")
                return
            }
            val event = decodeFrame(frame)
            if (event != null) onEvent(event)
        } catch (e: Exception) {
            logger.debug("[SSE] Parse error")
        }
    }

    /**
     * Maps a non-2xx handshake response to the error surfaced to the caller. 401/403 become an
     * [SseAuthException] so the UI can point the user at the server password.
     */
    private fun handshakeError(statusCode: Int): IOException =
        if (statusCode == 401 || statusCode == 403) SseAuthException(statusCode)
        else IOException("SSE failed: $statusCode")

    @Synchronized
    fun disconnect() {
        call?.cancel()
        call = null
    }
}
