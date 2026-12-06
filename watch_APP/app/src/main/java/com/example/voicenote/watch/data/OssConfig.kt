package com.example.voicenote.watch.data

import java.net.URLEncoder
import java.util.Locale

/**
 * 阿里云 OSS 配置。手表端没有设置界面，配置在构建时从
 * PC_APP/.env（或 watch_APP/oss.properties）注入到 BuildConfig。
 */
data class OssConfig(
    val endpoint: String,
    val bucket: String,
    val accessKeyId: String,
    val accessKeySecret: String,
    val region: String = "",
    val keyPrefix: String = DEFAULT_PREFIX
) {
    /** 去掉协议与末尾斜杠后的 Endpoint 主机名。 */
    val endpointHost: String
        get() {
            var host = endpoint.trim()
            if (host.startsWith("https://", ignoreCase = true)) {
                host = host.substring(8)
            } else if (host.startsWith("http://", ignoreCase = true)) {
                host = host.substring(7)
            }
            return host.trimEnd('/').substringBefore('/')
        }

    /** V4 签名所需的地域 ID；留空时从标准 Endpoint 推断。 */
    val resolvedRegion: String
        get() {
            val explicit = region.trim()
            if (explicit.isNotEmpty()) return explicit
            val label = endpointHost.lowercase(Locale.US)
                .split('.')
                .firstOrNull { it.startsWith("oss-") } ?: return ""
            var value = label.removePrefix("oss-")
            if (value.endsWith("-internal")) value = value.removeSuffix("-internal")
            if (value.isEmpty() || value.startsWith("accelerate")) return ""
            return value
        }

    /** 虚拟主机风格的请求域名：Bucket.Endpoint。 */
    val requestHost: String
        get() {
            val host = endpointHost
            val prefix = bucket.lowercase(Locale.US) + "."
            return if (host.lowercase(Locale.US).startsWith(prefix)) host else "$bucket.$host"
        }

    val normalizedPrefix: String
        get() {
            var prefix = keyPrefix.trim().replace('\\', '/')
            while (prefix.startsWith("/")) prefix = prefix.substring(1)
            if (prefix.isEmpty()) return DEFAULT_PREFIX
            if (!prefix.endsWith("/")) prefix += "/"
            return prefix
        }

    /** 生活（非代码）录音的对象前缀：Bucket 根目录的 non-coding/。 */
    val nonCodingPrefix: String
        get() = NON_CODING_PREFIX

    /** 旧版本曾把生活录音放在代码前缀下的 non-coding/ 子文件夹。 */
    val legacyNonCodingPrefix: String
        get() = normalizedPrefix + NON_CODING_PREFIX

    fun prefixFor(category: RecordingCategory): String =
        if (category == RecordingCategory.NON_CODING) nonCodingPrefix else normalizedPrefix

    /** 判断记录中的前缀是否属于当前存储配置。 */
    fun isKnownPrefix(prefix: String?, category: RecordingCategory): Boolean =
        if (category == RecordingCategory.NON_CODING) {
            prefix == nonCodingPrefix || prefix == legacyNonCodingPrefix
        } else {
            prefix == normalizedPrefix
        }

    /** 对象实际所在的前缀，兼容旧版的 recordings/non-coding/。 */
    fun remotePrefixFor(objectKey: String): String = when {
        objectKey.startsWith(legacyNonCodingPrefix) -> legacyNonCodingPrefix
        objectKey.startsWith(nonCodingPrefix) -> nonCodingPrefix
        else -> normalizedPrefix
    }

    /** 根据对象键判断录音分类，兼容旧版的 recordings/non-coding/。 */
    fun categoryFor(objectKey: String): RecordingCategory =
        if (objectKey.startsWith(nonCodingPrefix) ||
            objectKey.startsWith(legacyNonCodingPrefix)
        ) {
            RecordingCategory.NON_CODING
        } else {
            RecordingCategory.CODING
        }

    fun objectKeyFor(
        fileName: String,
        category: RecordingCategory = RecordingCategory.CODING
    ): String = prefixFor(category) + fileName

    val isComplete: Boolean
        get() = endpoint.isNotBlank() &&
            resolvedRegion.isNotBlank() &&
            bucket.isNotBlank() &&
            accessKeyId.isNotBlank() &&
            accessKeySecret.isNotBlank()

    /** 手表端没有“打开链接”的功能，仅用于日志排查。 */
    fun publicUrlFor(objectKey: String): String? {
        val base = endpointHost
        if (base.isEmpty()) return null
        val encoded = objectKey.split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
        return "https://$requestHost/$encoded"
    }

    companion object {
        const val DEFAULT_PREFIX = "recordings/"
        /** 生活（非代码）录音放在 Bucket 根目录的 non-coding 文件夹。 */
        const val NON_CODING_PREFIX = "non-coding/"
    }
}
