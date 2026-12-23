package io.muzimi.studio.shared.net

class ApiConfigException(message: String) : Exception(message)
class ApiRequestException(message: String) : Exception(message)

/**
 * Canonical HTTP(S) base URL for the backend, optionally behind a reverse-proxy path prefix.
 * The original input is normalized; queries, fragments, userinfo, and dot segments are rejected.
 */
@ConsistentCopyVisibility
data class ApiBaseUrl internal constructor(
    val scheme: String,
    val host: String,
    val port: Int,
    val prefix: String,
) {
    val isDefaultPort: Boolean get() = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)

    private val hostLiteral: String get() = if (host.contains(':')) "[$host]" else host

    val origin: String get() = buildString {
        append(scheme)
        append("://")
        append(hostLiteral)
        if (!isDefaultPort) {
            append(':')
            append(port)
        }
    }

    val canonical: String get() = origin + prefix
    val isLoopback: Boolean get() = isLoopbackHost(host)
    val isLocalAddress: Boolean get() = isLoopback || isPrivateLanHost(host)

    /** Only explicit private IPs / loopback can be preferred over a remote HTTPS endpoint. */
    fun remoteEndpoint(raw: String?): ApiBaseUrl? {
        if (raw.isNullOrBlank()) return null
        if (!isLocalAddress) throw ApiConfigException("双地址的主地址须为回环或私网 IP")
        val remote = parse(raw, allowLanHttp = false)
        if (remote.scheme != "https") throw ApiConfigException("远程地址必须使用 HTTPS")
        if (remote.origin == origin) throw ApiConfigException("远程地址与主地址不能同源")
        return remote
    }

    /** Appends a Contract A path to the configured reverse-proxy prefix. */
    fun resolve(apiPath: String): String {
        if (!apiPath.startsWith("/") || apiPath.startsWith("//")) {
            throw ApiRequestException("API 路径必须是以 / 开头的同源路径")
        }
        if (apiPath.contains("://") || apiPath.contains('\\') || apiPath.contains('?') || apiPath.contains('#')) {
            throw ApiRequestException("API 路径不得包含协议、查询或片段")
        }
        val segments = apiPath.split('/')
        if (segments.any { it == "." || it == ".." }) {
            throw ApiRequestException("API 路径不得包含点段")
        }
        return origin + prefix + apiPath
    }

    /** True only when [url] shares this profile's exact scheme, host, and effective port. */
    fun isSameOrigin(url: String): Boolean {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return false
        val urlScheme = url.substring(0, schemeEnd).lowercase()
        if (urlScheme != scheme) return false
        val rest = url.substring(schemeEnd + 3)
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        if (authority.contains('@')) return false
        val parsed = parseAuthority(authority, scheme) ?: return false
        return parsed.first == host && parsed.second == port
    }

    companion object {
        fun parse(raw: String, allowLanHttp: Boolean): ApiBaseUrl {
            val input = raw.trim()
            if (input.isEmpty()) throw ApiConfigException("地址不能为空")
            if (input.any { it.code < 0x20 || it.code == 0x7f || it == ' ' || it == '\\' }) {
                throw ApiConfigException("地址包含非法字符")
            }
            val schemeEnd = input.indexOf("://")
            if (schemeEnd <= 0) throw ApiConfigException("地址必须以 http:// 或 https:// 开头")
            val scheme = input.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") {
                throw ApiConfigException("仅支持 http:// 或 https://")
            }
            if (input.contains('?') || input.contains('#')) {
                throw ApiConfigException("Base URL 不得包含查询参数或片段")
            }
            val rest = input.substring(schemeEnd + 3)
            val slash = rest.indexOf('/')
            val authority = if (slash >= 0) rest.substring(0, slash) else rest
            val rawPath = if (slash >= 0) rest.substring(slash) else ""
            if (authority.isEmpty()) throw ApiConfigException("缺少主机地址")
            if (authority.contains('@')) throw ApiConfigException("Base URL 不得包含用户信息")
            val (host, port) = parseAuthority(authority, scheme)
                ?: throw ApiConfigException("主机或端口格式无效")
            if (scheme == "http") {
                when {
                    isLoopbackHost(host) -> Unit
                    !allowLanHttp -> throw ApiConfigException("明文 HTTP 仅允许回环地址；局域网私网需显式开启")
                    !isPrivateLanHost(host) -> throw ApiConfigException("明文 HTTP 仅允许回环或局域网私网地址")
                }
            }
            val prefix = normalizePrefix(rawPath)
            return ApiBaseUrl(scheme = scheme, host = host, port = port, prefix = prefix)
        }

        private fun parseAuthority(authority: String, scheme: String): Pair<String, Int>? {
            val defaultPort = if (scheme == "https") 443 else 80
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val host = authority.substring(1, close).lowercase()
                if (!isIpv6Literal(host)) return null
                val remainder = authority.substring(close + 1)
                val port = when {
                    remainder.isEmpty() -> defaultPort
                    remainder.startsWith(":") -> remainder.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    else -> return null
                }
                return host to port
            }
            if (authority.count { it == ':' } > 1) return null
            val colon = authority.lastIndexOf(':')
            val hostRaw = if (colon >= 0) authority.substring(0, colon) else authority
            val host = hostRaw.lowercase()
            if (host.isEmpty() || !isValidHostnameOrIpv4(host)) return null
            val port = if (colon >= 0) {
                authority.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            } else {
                defaultPort
            }
            return host to port
        }

        private fun normalizePrefix(rawPath: String): String {
            if (rawPath.isEmpty() || rawPath == "/") return ""
            val rawSegments = rawPath.split('/').filter { it.isNotEmpty() }
            val normalized = rawSegments.map { segment ->
                if (segment == "." || segment == "..") {
                    throw ApiConfigException("Base URL 路径不得包含 . 或 .. 片段")
                }
                val lower = segment.lowercase()
                if (lower == "%2e" || lower == "%2e%2e" || lower == ".%2e" || lower == "%2e.") {
                    throw ApiConfigException("Base URL 路径包含编码后的点段")
                }
                segment
            }
            return if (normalized.isEmpty()) "" else "/" + normalized.joinToString("/")
        }

        private fun isValidHostnameOrIpv4(host: String): Boolean {
            if (looksLikeIpv4(host)) return parseIpv4(host) != null
            if (host.length > 253 || host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
            return host.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '.' } &&
                host.split('.').all { label ->
                    label.isNotEmpty() && label.length <= 63 &&
                        !label.startsWith('-') && !label.endsWith('-') &&
                        label.any { it.isLetterOrDigit() }
                }
        }

        /** Strict RFC 4291 IPv6 literal parser (brackets already stripped); null for hostnames. */
        private fun parseIpv6(host: String): IntArray? {
            if (!host.contains(':')) return null
            if (host.contains(":::")) return null
            val doubleColon = host.indexOf("::")
            if (doubleColon >= 0 && host.indexOf("::", doubleColon + 1) >= 0) return null
            val left = if (doubleColon >= 0) host.substring(0, doubleColon) else host
            val right = if (doubleColon >= 0) host.substring(doubleColon + 2) else ""

            fun parseSide(side: String, allowIpv4Tail: Boolean, out: MutableList<Int>): Boolean {
                if (side.isEmpty()) return true
                val parts = side.split(':')
                for ((index, part) in parts.withIndex()) {
                    if (part.isEmpty()) return false
                    if (allowIpv4Tail && index == parts.lastIndex && part.contains('.')) {
                        val ipv4 = parseIpv4(part) ?: return false
                        out += (ipv4[0] shl 8) or ipv4[1]
                        out += (ipv4[2] shl 8) or ipv4[3]
                    } else {
                        if (part.length > 4) return false
                        if (!part.all { it in '0'..'9' || it in 'a'..'f' }) return false
                        out += part.toInt(16)
                    }
                }
                return true
            }

            val groups = mutableListOf<Int>()
            if (!parseSide(left, doubleColon < 0, groups)) return null
            val leftCount = groups.size
            if (!parseSide(right, true, groups)) return null
            val total = groups.size
            return if (doubleColon >= 0) {
                if (total >= 8) return null
                val result = IntArray(8)
                for (i in 0 until leftCount) result[i] = groups[i]
                val rightCount = total - leftCount
                for (i in 0 until rightCount) result[8 - rightCount + i] = groups[leftCount + i]
                result
            } else {
                if (total != 8) return null
                groups.toIntArray()
            }
        }

        private fun isIpv6Literal(host: String): Boolean = parseIpv6(host) != null

        private fun mappedIpv4(groups: IntArray): IntArray? {
            if (groups[0] != 0 || groups[1] != 0 || groups[2] != 0 || groups[3] != 0 || groups[4] != 0 || groups[5] != 0xffff) {
                return null
            }
            return intArrayOf(
                (groups[6] shr 8) and 0xff,
                groups[6] and 0xff,
                (groups[7] shr 8) and 0xff,
                groups[7] and 0xff,
            )
        }

        private fun looksLikeIpv4(host: String): Boolean =
            host.isNotEmpty() && host.all { it.isDigit() || it == '.' } && host.contains('.') &&
                host.split('.').size == 4

        private fun parseIpv4(host: String): IntArray? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val octets = IntArray(4)
            for (i in parts.indices) {
                val part = parts[i]
                if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
                if (part.length > 1 && part.first() == '0') return null // ambiguous octal literals
                val value = part.toIntOrNull() ?: return null
                if (value !in 0..255) return null
                octets[i] = value
            }
            return octets
        }

        private fun isLoopbackHost(host: String): Boolean {
            if (host == "localhost") return true
            parseIpv4(host)?.let { return it[0] == 127 }
            val groups = parseIpv6(host) ?: return false
            if (groups.take(6).all { it == 0 } && groups[6] == 0 && groups[7] == 1) return true
            mappedIpv4(groups)?.let { return it[0] == 127 }
            return false
        }

        private fun isPrivateLanHost(host: String): Boolean {
            parseIpv4(host)?.let { return isPrivateIpv4(it) }
            val groups = parseIpv6(host) ?: return false
            mappedIpv4(groups)?.let { return isPrivateIpv4(it) }
            val first = groups[0]
            val uniqueLocal = (first and 0xFE00) == 0xFC00
            val linkLocal = (first and 0xFFC0) == 0xFE80
            return uniqueLocal || linkLocal
        }

        private fun isPrivateIpv4(ip: IntArray): Boolean =
            ip[0] == 10 ||
                (ip[0] == 172 && ip[1] in 16..31) ||
                (ip[0] == 192 && ip[1] == 168) ||
                (ip[0] == 100 && ip[1] in 64..127)
    }
}

internal fun encodePathSegment(value: String): String = percentEncode(value, encodeSlash = true)

internal fun encodeQueryComponent(value: String): String = percentEncode(value, encodeSlash = true)

private fun percentEncode(value: String, encodeSlash: Boolean): String = buildString {
    val bytes = value.encodeToByteArray()
    for (byte in bytes) {
        val code = byte.toInt() and 0xFF
        val ch = code.toChar()
        val unreserved = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~'
        if (unreserved || (!encodeSlash && ch == '/')) {
            append(ch)
        } else {
            append('%')
            append(HEX[code shr 4])
            append(HEX[code and 0x0F])
        }
    }
}

private const val HEX = "0123456789ABCDEF"
