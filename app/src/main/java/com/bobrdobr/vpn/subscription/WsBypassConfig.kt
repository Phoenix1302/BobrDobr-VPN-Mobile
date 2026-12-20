package com.bobrdobr.vpn.subscription

import org.json.JSONObject
import java.net.URI

/**
 * Validated WebSocket bypass configuration delivered by VPN panel v1.5.0+ (`ws_bypass` JSON object).
 *
 * Security notes:
 * - [authSecret] is ALWAYS treated as raw UTF-8 bytes (`toByteArray(Charsets.UTF_8)`), never hex-decoded.
 * - [toString] redacts [authSecret] so secrets never leak into logs or crash reports.
 */
data class WsBypassConfig(
    val enabled: Boolean = false,
    val mode: String = DEFAULT_MODE,
    val wsUrl: String = "",
    val authSecret: String = "",
    val sni: String = "",
    val noDtls: Boolean = true,
    val mtu: Int = DEFAULT_MTU,
    val maxRawChunkBytes: Int = DEFAULT_MAX_RAW_CHUNK_YC,
    val pingIntervalSec: Int = DEFAULT_PING_INTERVAL_SEC,
    val rotateTtlSec: Int = DEFAULT_ROTATE_TTL_SEC,
    val reconnectGraceSec: Int = DEFAULT_RECONNECT_GRACE_SEC,
    val coalesceMs: Int = DEFAULT_COALESCE_MS_YC,
    val minFrameGapMs: Int = DEFAULT_MIN_FRAME_GAP_MS_YC
) {
    override fun toString(): String {
        val secretMarker = if (authSecret.isEmpty()) "<empty>" else "<redacted:${authSecret.toByteArray(Charsets.UTF_8).size}B>"
        return "WsBypassConfig(enabled=$enabled, mode=$mode, wsUrl=${redactUrl(wsUrl)}, authSecret=$secretMarker, " +
            "sni=$sni, noDtls=$noDtls, mtu=$mtu, maxRawChunkBytes=$maxRawChunkBytes, " +
            "pingIntervalSec=$pingIntervalSec, rotateTtlSec=$rotateTtlSec, reconnectGraceSec=$reconnectGraceSec, " +
            "coalesceMs=$coalesceMs, minFrameGapMs=$minFrameGapMs)"
    }

    /**
     * Validates this configuration before persisting or passing to the native engine.
     * Never includes [authSecret] or URL query strings in error messages.
     */
    fun validate(allowInsecureWs: Boolean = false): Result<WsBypassConfig> {
        if (!enabled) return Result.success(this)

        if (mode !in SUPPORTED_MODES) {
            return Result.failure(IllegalArgumentException("Неподдерживаемый режим резервного канала: $mode"))
        }

        val trimmedUrl = wsUrl.trim()
        if (trimmedUrl.isEmpty()) {
            return Result.failure(IllegalArgumentException("Адрес резервного канала (ws_url) не задан"))
        }
        val uri = try {
            URI(trimmedUrl)
        } catch (_: Exception) {
            return Result.failure(IllegalArgumentException("Некорректный формат адреса резервного канала"))
        }
        val scheme = uri.scheme?.lowercase() ?: ""
        if (scheme != "wss" && !(allowInsecureWs && scheme == "ws")) {
            return Result.failure(IllegalArgumentException("Адрес резервного канала должен использовать схему wss://"))
        }
        if (uri.host.isNullOrBlank()) {
            return Result.failure(IllegalArgumentException("В адресе резервного канала отсутствует хост"))
        }

        val secretByteLen = authSecret.toByteArray(Charsets.UTF_8).size
        if (secretByteLen < MIN_AUTH_SECRET_BYTES) {
            return Result.failure(
                IllegalArgumentException("Секрет резервного канала слишком короткий (минимум $MIN_AUTH_SECRET_BYTES байт)")
            )
        }

        if (sni.isBlank()) {
            return Result.failure(IllegalArgumentException("Не задан SNI-домен для резервного канала"))
        }

        if (mtu !in MIN_MTU..MAX_MTU) {
            return Result.failure(IllegalArgumentException("Некорректный MTU для резервного канала: $mtu"))
        }

        val maxAllowedChunk = if (mode == MODE_YC_APIGW) DEFAULT_MAX_RAW_CHUNK_YC else DEFAULT_MAX_RAW_CHUNK_RAW_WS
        if (maxRawChunkBytes !in 1..maxAllowedChunk) {
            return Result.failure(
                IllegalArgumentException("Недопустимый размер чанка для режима $mode: $maxRawChunkBytes (1..$maxAllowedChunk)")
            )
        }

        if (pingIntervalSec <= 0) {
            return Result.failure(IllegalArgumentException("Интервал keepalive должен быть больше 0"))
        }
        if (rotateTtlSec <= 0) {
            return Result.failure(IllegalArgumentException("TTL ротации должен быть больше 0"))
        }
        if (reconnectGraceSec <= 0) {
            return Result.failure(IllegalArgumentException("Окно переподключения должно быть больше 0"))
        }
        if (mode == MODE_YC_APIGW && (coalesceMs == 0 || minFrameGapMs == 0)) {
            return Result.failure(IllegalArgumentException("Для yc-apigw coalesce_ms и min_frame_gap_ms должны быть положительными"))
        }
        if (coalesceMs < 0) {
            return Result.failure(IllegalArgumentException("Окно коалесинга не может быть отрицательным"))
        }
        if (minFrameGapMs < 0) {
            return Result.failure(IllegalArgumentException("Минимальный интервал между фреймами не может быть отрицательным"))
        }

        return Result.success(
            copy(
                wsUrl = trimmedUrl,
                sni = sni.trim(),
                noDtls = true // TCP-only is enforced when WS bypass is active.
            )
        )
    }

    /**
     * Serializes all fields for storage inside Android Keystore / EncryptedSharedPreferences.
     */
    fun toStorageJson(): String {
        return JSONObject().apply {
            put("enabled", enabled)
            put("mode", mode)
            put("ws_url", wsUrl)
            put("auth_secret", authSecret)
            put("sni", sni)
            put("no_dtls", noDtls)
            put("mtu", mtu)
            put("max_raw_chunk_bytes", maxRawChunkBytes)
            put("ping_interval_sec", pingIntervalSec)
            put("rotate_ttl_sec", rotateTtlSec)
            put("reconnect_grace_sec", reconnectGraceSec)
            put("coalesce_ms", coalesceMs)
            put("min_frame_gap_ms", minFrameGapMs)
        }.toString()
    }

    companion object {
        const val MODE_YC_APIGW = "yc-apigw"
        const val MODE_RAW_WS = "ws-rfc6455"
        const val DEFAULT_MODE = MODE_YC_APIGW
        val SUPPORTED_MODES = setOf(MODE_YC_APIGW, MODE_RAW_WS)

        const val MIN_AUTH_SECRET_BYTES = 16
        const val DEFAULT_MTU = 1320
        const val MIN_MTU = 1280
        const val MAX_MTU = 1500
        const val DEFAULT_MAX_RAW_CHUNK_YC = 22528
        const val DEFAULT_MAX_RAW_CHUNK_RAW_WS = 32768
        const val DEFAULT_PING_INTERVAL_SEC = 35
        const val DEFAULT_ROTATE_TTL_SEC = 3120
        const val DEFAULT_RECONNECT_GRACE_SEC = 60
        const val DEFAULT_COALESCE_MS_YC = 5
        const val DEFAULT_MIN_FRAME_GAP_MS_YC = 8
        const val DEFAULT_COALESCE_MS_RAW_WS = 0
        const val DEFAULT_MIN_FRAME_GAP_MS_RAW_WS = 0

        /**
         * Parses `ws_bypass` from a subscription JSON response.
         * Returns `(disabledConfig, errorMessage)` on invalid payload without throwing or leaking secrets.
         */
        fun parseFromSubscriptionJson(
            obj: JSONObject?,
            serverHost: String,
            allowInsecureWs: Boolean = false
        ): Pair<WsBypassConfig, String?> {
            if (obj == null || !obj.optBoolean("enabled", false)) {
                return WsBypassConfig(enabled = false) to null
            }

            val mode = obj.optString("mode", "").trim().ifBlank { DEFAULT_MODE }
            val defaultMaxChunk = if (mode == MODE_RAW_WS) DEFAULT_MAX_RAW_CHUNK_RAW_WS else DEFAULT_MAX_RAW_CHUNK_YC
            val defaultCoalesceMs = if (mode == MODE_RAW_WS) DEFAULT_COALESCE_MS_RAW_WS else DEFAULT_COALESCE_MS_YC
            val defaultMinGapMs = if (mode == MODE_RAW_WS) DEFAULT_MIN_FRAME_GAP_MS_RAW_WS else DEFAULT_MIN_FRAME_GAP_MS_YC

            val candidate = WsBypassConfig(
                enabled = true,
                mode = mode,
                wsUrl = obj.optString("ws_url", "").trim(),
                authSecret = obj.optString("auth_secret", ""),
                sni = obj.optString("sni", "").trim().ifBlank { serverHost.trim() },
                noDtls = if (obj.has("no_dtls") && !obj.isNull("no_dtls")) obj.optBoolean("no_dtls", true) else true,
                mtu = obj.optIntOrDefault("mtu", DEFAULT_MTU),
                maxRawChunkBytes = obj.optIntOrDefault("max_raw_chunk_bytes", defaultMaxChunk),
                pingIntervalSec = obj.optIntOrDefault("ping_interval_sec", DEFAULT_PING_INTERVAL_SEC),
                rotateTtlSec = obj.optIntOrDefault("rotate_ttl_sec", DEFAULT_ROTATE_TTL_SEC),
                reconnectGraceSec = obj.optIntOrDefault("reconnect_grace_sec", DEFAULT_RECONNECT_GRACE_SEC),
                coalesceMs = obj.optIntOrDefault("coalesce_ms", defaultCoalesceMs),
                minFrameGapMs = obj.optIntOrDefault("min_frame_gap_ms", defaultMinGapMs)
            )

            return candidate.validate(allowInsecureWs).fold(
                onSuccess = { validated -> validated to null },
                onFailure = { err -> WsBypassConfig(enabled = false) to (err.message ?: "Некорректные параметры резервного канала") }
            )
        }

        fun fromStorageJson(jsonStr: String?, allowInsecureWs: Boolean = false): WsBypassConfig {
            if (jsonStr.isNullOrBlank()) return WsBypassConfig(enabled = false)
            return try {
                val obj = JSONObject(jsonStr)
                val (cfg, _) = parseFromSubscriptionJson(obj, obj.optString("sni", ""), allowInsecureWs)
                cfg
            } catch (_: Exception) {
                WsBypassConfig(enabled = false)
            }
        }

        private fun JSONObject.optIntOrDefault(key: String, default: Int): Int {
            if (!has(key) || isNull(key)) return default
            return when (val v = opt(key)) {
                is Number -> v.toInt()
                is String -> v.trim().toIntOrNull() ?: Int.MIN_VALUE
                else -> Int.MIN_VALUE
            }
        }

        private fun redactUrl(raw: String): String {
            if (raw.isBlank()) return ""
            return try {
                val uri = URI(raw.trim())
                val scheme = uri.scheme ?: return "<redacted>"
                val host = uri.host ?: return "<redacted>"
                val port = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$port${uri.path.orEmpty()}"
            } catch (_: Exception) {
                "<redacted>"
            }
        }
    }
}
