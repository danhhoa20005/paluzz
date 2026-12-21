package com.edusing.chamcongtvbox.data.local

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Cấu hình định danh & địa chỉ kết nối Server Trung Tâm ở cấp toàn thiết bị:
 * - Độc lập với từng chế độ [com.edusing.chamcongtvbox.domain.model.AppMode] (`PALUZZ`, `DIEMDANH`, `DONTRA`),
 *   đảm bảo khi chuyển chế độ từ xa trên Server Trung Tâm không bao giờ bị đứt phiên điều khiển.
 */
data class CentralClientConfig(
    val serverUrl: String = "",
    val deviceId: String = "",
    val deviceToken: String = "",
    val pairingCode: String = "",
    val enrollmentKey: String = "",
    val boxName: String = "",
    val groupName: String = "",
    val appliedRevision: Int = 0,
)

class CentralConfigStore(context: Context) {

    private val appContext = context.applicationContext
    private val secureRandom = SecureRandom()
    private val fallbackPrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_FALLBACK, Context.MODE_PRIVATE)
    private val encryptedPrefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            PREFS_ENCRYPTED,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }.getOrElse { fallbackPrefs }

    private val lock = Any()
    private val _configFlow = MutableStateFlow(loadOrInitializeInternal())
    val configFlow: StateFlow<CentralClientConfig> = _configFlow.asStateFlow()

    fun load(): CentralClientConfig = _configFlow.value

    fun update(transform: (CentralClientConfig) -> CentralClientConfig): CentralClientConfig = synchronized(lock) {
        val current = _configFlow.value
        val rawNext = transform(current)
        val normalizedNext = rawNext.copy(
            serverUrl = normalizeServerUrlList(rawNext.serverUrl),
            deviceId = rawNext.deviceId.trim().ifBlank { current.deviceId.ifBlank { generateStableDeviceId() } },
            deviceToken = rawNext.deviceToken.trim().ifBlank { current.deviceToken.ifBlank { generateRandomHex(24) } },
            pairingCode = sanitizePairingCode(rawNext.pairingCode).ifBlank { current.pairingCode.ifBlank { generatePairingCode() } },
            enrollmentKey = rawNext.enrollmentKey.trim(),
            boxName = rawNext.boxName.trim().take(80),
            groupName = rawNext.groupName.trim().take(80),
            appliedRevision = rawNext.appliedRevision.coerceAtLeast(0),
        )
        persistLocked(normalizedNext)
        _configFlow.value = normalizedNext
        normalizedNext
    }

    private fun loadOrInitializeInternal(): CentralClientConfig = synchronized(lock) {
        val raw = readRawJson()
        val parsed = runCatching {
            if (raw.isNullOrBlank()) null else JSONObject(raw)
        }.getOrNull()

        val devId = parsed?.optString("deviceId", "")?.trim().orEmpty().ifBlank { generateStableDeviceId() }
        val devToken = parsed?.optString("deviceToken", "")?.trim().orEmpty().ifBlank { generateRandomHex(24) }
        val pairCode = sanitizePairingCode(parsed?.optString("pairingCode", "").orEmpty()).ifBlank { generatePairingCode() }
        val cfg = CentralClientConfig(
            serverUrl = normalizeServerUrlList(parsed?.optString("serverUrl", "").orEmpty()),
            deviceId = devId,
            deviceToken = devToken,
            pairingCode = pairCode,
            enrollmentKey = parsed?.optString("enrollmentKey", "")?.trim().orEmpty(),
            boxName = parsed?.optString("boxName", "")?.trim().orEmpty(),
            groupName = parsed?.optString("groupName", "")?.trim().orEmpty(),
            appliedRevision = parsed?.optInt("appliedRevision", 0)?.coerceAtLeast(0) ?: 0,
        )
        if (parsed == null ||
            parsed.optString("deviceId").isBlank() ||
            parsed.optString("deviceToken").isBlank() ||
            parsed.optString("pairingCode").isBlank()
        ) {
            persistLocked(cfg)
        }
        cfg
    }

    private fun persistLocked(cfg: CentralClientConfig) {
        val json = JSONObject()
            .put("serverUrl", cfg.serverUrl)
            .put("deviceId", cfg.deviceId)
            .put("deviceToken", cfg.deviceToken)
            .put("pairingCode", cfg.pairingCode)
            .put("enrollmentKey", cfg.enrollmentKey)
            .put("boxName", cfg.boxName)
            .put("groupName", cfg.groupName)
            .put("appliedRevision", cfg.appliedRevision)
            .toString()

        runCatching {
            encryptedPrefs.edit().putString(KEY_CENTRAL_JSON, json).commit()
        }
        if (encryptedPrefs !== fallbackPrefs) {
            runCatching {
                val b64 = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                fallbackPrefs.edit().putString(KEY_CENTRAL_B64, b64).commit()
            }
        }
    }

    private fun readRawJson(): String? {
        val primary = runCatching { encryptedPrefs.getString(KEY_CENTRAL_JSON, null) }.getOrNull()
        if (!primary.isNullOrBlank()) return primary
        val b64 = runCatching { fallbackPrefs.getString(KEY_CENTRAL_B64, null) }.getOrNull()
        if (!b64.isNullOrBlank()) {
            return runCatching { String(Base64.decode(b64, Base64.NO_WRAP), Charsets.UTF_8) }.getOrNull()
        }
        return runCatching { fallbackPrefs.getString(KEY_CENTRAL_JSON, null) }.getOrNull()
    }

    private fun generateStableDeviceId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()?.trim().orEmpty()
        if (androidId.length >= 8 && androidId != "9774d56d682e549c") {
            val digest = MessageDigest.getInstance("SHA-256").digest("paluzz|$androidId".toByteArray(Charsets.UTF_8))
            val hex = digest.take(6).joinToString("") { "%02x".format(it) }
            return "paluzz_$hex"
        }
        return "paluzz_${generateRandomHex(6)}"
    }

    private fun generateRandomHex(numBytes: Int): String {
        val bytes = ByteArray(numBytes)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun generatePairingCode(): String {
        val a = 100 + secureRandom.nextInt(900)
        val b = 100 + secureRandom.nextInt(900)
        return "$a-$b"
    }

    companion object {
        private const val PREFS_ENCRYPTED = "chamcong_central_secure_v1"
        private const val PREFS_FALLBACK = "chamcong_central_backup_v1"
        private const val KEY_CENTRAL_JSON = "central_config_v1"
        private const val KEY_CENTRAL_B64 = "central_config_v1_b64"

        fun sanitizePairingCode(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return if (digits.length == 6) "${digits.substring(0, 3)}-${digits.substring(3, 6)}" else ""
        }

        /** Chuẩn hóa 1 URL Server Trung Tâm (`http://...` hoặc `https://...`, bỏ dấu `/` cuối). */
        fun normalizeSingleServerUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            s = when {
                s.startsWith("ws://", ignoreCase = true) -> "http://" + s.substring(5)
                s.startsWith("wss://", ignoreCase = true) -> "https://" + s.substring(6)
                !s.contains("://") -> {
                    val lower = s.lowercase(Locale.ROOT)
                    val isLocal = lower.startsWith("localhost") ||
                        lower.startsWith("127.") ||
                        lower.startsWith("10.") ||
                        lower.startsWith("192.168.") ||
                        lower.matches(Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*")) ||
                        lower.contains(".local") ||
                        lower.contains(":")
                    (if (isLocal) "http://" else "https://") + s
                }
                else -> s
            }
            return runCatching {
                val uri = URI(s)
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return ""
                if (scheme != "http" && scheme != "https") return ""
                val host = uri.host?.lowercase(Locale.ROOT)?.trim() ?: return ""
                if (host.isEmpty()) return ""
                val portPart = if (uri.port > 0 &&
                    !((scheme == "http" && uri.port == 80) || (scheme == "https" && uri.port == 443))
                ) ":${uri.port}" else ""
                val cleanPath = (uri.rawPath ?: "").trimEnd('/')
                "$scheme://$host$portPart$cleanPath"
            }.getOrDefault("")
        }

        /** Hỗ trợ nhập 1 hoặc nhiều địa chỉ dự phòng cách nhau bằng dấu phẩy `,` hoặc chấm phẩy `;`. */
        fun normalizeServerUrlList(raw: String): String {
            if (raw.isBlank()) return ""
            return raw.split(',', ';')
                .map { normalizeSingleServerUrl(it) }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(", ")
        }

        fun splitCandidateUrls(raw: String): List<String> =
            raw.split(',', ';')
                .map { normalizeSingleServerUrl(it) }
                .filter { it.isNotEmpty() }
                .distinct()
    }
}
