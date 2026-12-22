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

    /**
     * Luôn sinh định danh ngẫu nhiên mật mã độc lập cho từng máy và lưu bền vững (TUYỆT ĐỐI không dẫn xuất từ ANDROID_ID
     * vì các lô Android TV Box AOSP phổ thông xuất xưởng cùng bản ROM thường mang chung một ANDROID_ID!).
     */
    private fun generateStableDeviceId(): String {
        val hw = runCatching { HardwareBoxIdentity.getFast(appContext) }.getOrNull()
        if (hw != null && hw.hwSource in setOf("MAC", "SOC", "DRM")) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("PALUZZ:${hw.hwFingerprint}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "paluzz_${digest.take(12)}"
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

        const val DEFAULT_ECOSYSTEM_CENTRAL_URL = "https://cmis.io.vn"
        private const val DEFAULT_CENTRAL_LAN_PORT = 9090
        private val IPV4_LITERAL_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
        private val PRIVATE_172_REGEX = Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\..*")

        fun isExplicitLanOnlyServerSetting(raw: String): Boolean {
            val clean = raw.trim().lowercase(Locale.ROOT)
            return clean == "local" || clean == "lan" || clean == "off" || clean == "none"
        }

        /** Chuẩn hóa 1 URL Server Trung Tâm (`http://...` hoặc `https://...`, bỏ dấu `/` và đuôi endpoint thừa). */
        fun normalizeSingleServerUrl(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty() || isExplicitLanOnlyServerSetting(s)) return ""
            s = s.substringBefore('#').substringBefore('?').trim()
            if (s.isEmpty()) return ""

            var autoAttachLanPort = false
            s = when {
                s.startsWith("ws://", ignoreCase = true) -> "http://" + s.substring(5)
                s.startsWith("wss://", ignoreCase = true) -> "https://" + s.substring(6)
                s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
                !s.contains("://") -> {
                    val hostAndPort = s.substringBefore('/')
                    val rawHost: String
                    val explicitPort: Int?
                    if (hostAndPort.startsWith("[")) {
                        rawHost = hostAndPort.substringBefore(']', hostAndPort) + "]"
                        explicitPort = hostAndPort.substringAfter("]:", "").toIntOrNull()
                    } else if (hostAndPort.count { it == ':' } == 1) {
                        rawHost = hostAndPort.substringBefore(':')
                        explicitPort = hostAndPort.substringAfter(':').toIntOrNull()
                    } else {
                        rawHost = hostAndPort
                        explicitPort = null
                    }
                    val lowerHost = rawHost.lowercase(Locale.ROOT)
                    val isLocalHost = lowerHost == "localhost" ||
                        lowerHost == "[::1]" ||
                        lowerHost.startsWith("127.") ||
                        lowerHost.startsWith("10.") ||
                        lowerHost.startsWith("192.168.") ||
                        PRIVATE_172_REGEX.matches(lowerHost) ||
                        lowerHost.endsWith(".local")
                    val isIpv4 = IPV4_LITERAL_REGEX.matches(lowerHost)
                    when {
                        explicitPort == 443 -> "https://$s"
                        isLocalHost || isIpv4 -> {
                            if (explicitPort == null) autoAttachLanPort = true
                            "http://$s"
                        }
                        explicitPort != null -> "http://$s"
                        else -> "https://$s"
                    }
                }
                else -> return ""
            }
            return runCatching {
                val uri = URI(s)
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return ""
                if (scheme != "http" && scheme != "https") return ""
                val host = uri.host?.lowercase(Locale.ROOT)?.trim() ?: return ""
                if (host.isEmpty()) return ""
                val resolvedPort = when {
                    uri.port > 0 -> uri.port
                    autoAttachLanPort && scheme == "http" -> DEFAULT_CENTRAL_LAN_PORT
                    else -> -1
                }
                val portPart = if (resolvedPort > 0 &&
                    !((scheme == "http" && resolvedPort == 80) || (scheme == "https" && resolvedPort == 443))
                ) ":${resolvedPort}" else ""
                var cleanPath = (uri.rawPath ?: "").trimEnd('/')
                val lowerPath = cleanPath.lowercase(Locale.ROOT)
                for (suffix in listOf("/ws/device", "/ws/admin", "/api/device/sync", "/api/health", "/index.html")) {
                    if (lowerPath.endsWith(suffix)) {
                        cleanPath = cleanPath.dropLast(suffix.length).trimEnd('/')
                        break
                    }
                }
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
