package com.stocklite.plugin.util

import com.stocklite.plugin.service.ApiLogger
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URL
import java.nio.charset.Charset
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

object HttpUtil {

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
    private const val TIMEOUT = 10_000

    /** 失败原因分类回调：仅在整次 get（含 IPv6 兜底）彻底失败时回调一次，供调用方展示诊断信息 */
    fun get(url: String, referer: String? = null, charset: String = "UTF-8",
            label: String? = null, silent: Boolean = false, timeoutMs: Int = TIMEOUT,
            onFail: ((ProbeErrorKind) -> Unit)? = null): String? {
        var reported = false
        val onFailOnce: (ProbeErrorKind) -> Unit = { kind ->
            if (onFail != null && !reported) { reported = true; onFail(kind) }
        }
        val body = getHttp(url, referer, charset, label, silent, timeoutMs, onFailOnce)
        if (body != null) return body
        // 东财在部分网络下 IPv4 握手后被重置，而 IPv6 正常；Java 默认优先 IPv4，故失败后改走 IPv6 直连
        val v6 = if (supportsIpv6Fallback(url)) getViaIpv6(url, referer, charset, label, silent, timeoutMs, onFailOnce) else null
        if (v6 == null && onFail != null && !reported) onFail(ProbeErrorKind.OTHER)
        return v6
    }

    private fun classifyError(e: Exception): ProbeErrorKind = when (e) {
        is java.net.UnknownHostException -> ProbeErrorKind.DNS
        is java.net.SocketTimeoutException -> ProbeErrorKind.TIMEOUT
        is javax.net.ssl.SSLException -> ProbeErrorKind.SSL
        is java.net.ConnectException -> ProbeErrorKind.REFUSED
        is java.io.IOException -> ProbeErrorKind.IO
        else -> ProbeErrorKind.OTHER
    }

    private fun getHttp(url: String, referer: String?, charset: String, label: String?,
                        silent: Boolean, timeoutMs: Int,
                        onFail: ((ProbeErrorKind) -> Unit)?): String? {
        val t0 = System.currentTimeMillis()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            if (referer != null) conn.setRequestProperty("Referer", referer)
            conn.setRequestProperty("Accept", "*/*")
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            val code = conn.responseCode
            val body = if (code == 200) String(conn.inputStream.readBytes(), Charset.forName(charset)) else null
            conn.disconnect()
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, referer, null,
                    code == 200, code, System.currentTimeMillis() - t0, body)
            }
            if (body == null && onFail != null && !supportsIpv6Fallback(url)) onFail(ProbeErrorKind.OTHER)
            body
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, referer, null,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            // 东财还有 IPv6 兜底，等兜底也失败再报告，避免 IPv6 成功时误报
            if (onFail != null && !supportsIpv6Fallback(url)) onFail(classifyError(e))
            null
        }
    }

    private fun supportsIpv6Fallback(url: String): Boolean = try {
        URI(url).host?.endsWith("eastmoney.com") == true
    } catch (_: Exception) { false }

    /**
     * 手动解析 IPv6 地址后用 SSLSocket 直连（SNI/Host 仍用域名，证书按域名校验）。
     * HttpURLConnection 无法指定地址族，Java 优先取 IPv4 地址，这里绕过它。
     */
    private fun getViaIpv6(url: String, referer: String?, charset: String, label: String?,
                           silent: Boolean, timeoutMs: Int,
                           onFail: ((ProbeErrorKind) -> Unit)?): String? {
        val t0 = System.currentTimeMillis()
        var socket: SSLSocket? = null
        return try {
            val uri  = URI(url)
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val addr = InetAddress.getAllByName(host).filterIsInstance<Inet6Address>().firstOrNull()
                ?: return null
            val path = uri.rawPath.ifEmpty { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val s = SSLContext.getDefault().socketFactory.createSocket() as SSLSocket
            socket = s
            s.sslParameters = s.sslParameters.apply {
                serverNames = listOf<SNIServerName>(SNIHostName(host))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            s.connect(InetSocketAddress(addr, port), timeoutMs)
            s.soTimeout = timeoutMs
            s.startHandshake()
            val req = buildString {
                append("GET $path HTTP/1.1\r\n")
                append("Host: $host\r\n")
                append("User-Agent: $UA\r\n")
                if (referer != null) append("Referer: $referer\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n\r\n")
            }
            s.outputStream.write(req.toByteArray(Charsets.UTF_8))
            s.outputStream.flush()
            val raw  = String(s.inputStream.readBytes(), Charset.forName(charset))
            val split = raw.indexOf("\r\n\r\n")
            if (split < 0) return null
            val head = raw.substring(0, split)
            if (!head.startsWith("HTTP/1.1 200") && !head.startsWith("HTTP/1.0 200")) return null
            var body = raw.substring(split + 4)
            if (head.contains("Transfer-Encoding: chunked", ignoreCase = true)) body = decodeChunked(body)
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET(IPv6)", url, referer, null,
                    true, 200, System.currentTimeMillis() - t0, body)
            }
            body
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET(IPv6)", url, referer, null,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            onFail?.invoke(classifyError(e))
            null
        } finally {
            try { socket?.close() } catch (_: Exception) { }
        }
    }

    private fun decodeChunked(body: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < body.length) {
            val lineEnd = body.indexOf("\r\n", i)
            if (lineEnd < 0) break
            val size = body.substring(i, lineEnd).trim().substringBefore(';').toIntOrNull(16) ?: break
            if (size == 0) break
            val start = lineEnd + 2
            val end   = minOf(start + size, body.length)
            sb.append(body, start, end)
            i = end + 2
        }
        return sb.toString()
    }

    /** GET 原始字节（聊天图片等二进制资源）；非 200 或网络失败返回 null */
    fun getBytes(url: String, timeoutMs: Int = 10_000, label: String? = null,
                 headers: Map<String, String> = emptyMap(), silent: Boolean = true): ByteArray? {
        val t0 = System.currentTimeMillis()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setRequestProperty("Accept", "*/*")
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = timeoutMs
            val code = conn.responseCode
            val bytes = if (code == 200) conn.inputStream.use { it.readBytes() } else null
            conn.disconnect()
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, null, null,
                    code == 200, code, System.currentTimeMillis() - t0,
                    if (bytes != null) "<${bytes.size} bytes>" else null)
            }
            bytes
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, null, null,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            null
        }
    }

    /** 读取 GBK 编码响应（新浪 API 专用） */
    fun getGbk(url: String, referer: String? = null, label: String? = null,
               silent: Boolean = false): String? =
        get(url, referer, "GBK", label, silent)

    /**
     * JSON POST 请求，用于调用 AI API 等需要发送 Body 的接口。
     * @param timeoutMs  读取超时（AI 响应通常较慢，默认 45 秒）
     * @return Pair(statusCode, body)；-1 表示网络异常；errorStream 的内容作为 body 返回，便于展示错误信息
     */
    fun post(url: String, json: String, authHeader: String? = null, timeoutMs: Int = 45_000,
             label: String? = null, headers: Map<String, String> = emptyMap(),
             silent: Boolean = false): Pair<Int, String?> {
        val t0 = System.currentTimeMillis()
        // Authorization header 中的 Bearer token 脱敏：只保留前8位；请求体里的图片 base64 也省略，避免日志刷屏
        val sanitizedReqBody = (if (authHeader != null)
            json.replace(Regex("\"(sk-[A-Za-z0-9]{4})[A-Za-z0-9]+\""), "\"$1…\"")
        else json).replace(Regex("data:image/[A-Za-z0-9.+-]+;base64,[A-Za-z0-9+/=]+"), "data:image/…;base64,<omitted>")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("Accept", "application/json")
            if (authHeader != null) conn.setRequestProperty("Authorization", authHeader)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.connectTimeout = TIMEOUT
            conn.readTimeout    = timeoutMs
            conn.doOutput = true
            val bodyBytes = json.toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Content-Length", bodyBytes.size.toString())
            conn.outputStream.use { it.write(bodyBytes) }
            val code   = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body   = stream?.use { String(it.readBytes(), Charsets.UTF_8) }
            conn.disconnect()
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "POST", url, null, sanitizedReqBody,
                    code in 200..299, code, System.currentTimeMillis() - t0, body)
            }
            code to body
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "POST", url, null, sanitizedReqBody,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            -1 to e.message
        }
    }

    /**
     * SSE 流式 POST：用于 AI 流式输出，逐行读取服务端推送。
     *
     * 与 [post] 的区别：不缓整个响应体，读到一行就回调一行；回调返回 false 即停止读取并断开连接，
     * 供「停止生成」使用。成功流不写响应体到日志（推理过程较长，避免日志膨胀），失败时记录错误响应。
     *
     * @param timeoutMs 读超时：SSE 每收到一段数据都会重置，需覆盖两次推送之间的最大间隔
     * @param onLine    每读到一行（已去掉换行符）调用一次，返回 false 中止
     * @return Pair(statusCode, 原始响应)；非 2xx 时第二项为服务端错误响应体
     */
    fun postSse(url: String, json: String, authHeader: String? = null, timeoutMs: Int = 120_000,
                label: String? = null, onLine: (String) -> Boolean): Pair<Int, String?> {
        val t0 = System.currentTimeMillis()
        val sanitizedReqBody = if (authHeader != null)
            json.replace(Regex("\"(sk-[A-Za-z0-9]{4})[A-Za-z0-9]+\""), "\"$1…\"")
        else json
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.setRequestProperty("Accept", "text/event-stream")
            if (authHeader != null) conn.setRequestProperty("Authorization", authHeader)
            conn.connectTimeout = TIMEOUT
            conn.readTimeout    = timeoutMs
            conn.doOutput = true
            val bodyBytes = json.toByteArray(Charsets.UTF_8)
            conn.setRequestProperty("Content-Length", bodyBytes.size.toString())
            conn.outputStream.use { it.write(bodyBytes) }

            val code   = conn.responseCode
            var errMsg: String? = null
            if (code !in 200..299) {
                errMsg = conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }
            } else {
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (!onLine(line)) break
                    }
                }
            }
            conn.disconnect()
            ApiLogger.log(label ?: urlLabel(url), "POST(SSE)", url, null, sanitizedReqBody,
                code in 200..299, code, System.currentTimeMillis() - t0, errMsg)
            code to errMsg
        } catch (e: Exception) {
            ApiLogger.log(label ?: urlLabel(url), "POST(SSE)", url, null, sanitizedReqBody,
                false, -1, System.currentTimeMillis() - t0, e.message)
            -1 to e.message
        } finally {
            try { conn?.disconnect() } catch (_: Exception) { }
        }
    }

    /**
     * 带 HTTP 状态码的 GET，用于检测限流（429）等非 200 响应。
     * @return Pair(statusCode, body)，网络异常时 statusCode = -1
     */
    fun getWithStatus(url: String, referer: String? = null, charset: String = "UTF-8",
                      authHeader: String? = null, label: String? = null,
                      headers: Map<String, String> = emptyMap(),
                      silent: Boolean = false): Pair<Int, String?> {
        val t0 = System.currentTimeMillis()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            if (referer    != null) conn.setRequestProperty("Referer",       referer)
            if (authHeader != null) conn.setRequestProperty("Authorization", authHeader)
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.setRequestProperty("Accept", "*/*")
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = TIMEOUT
            val code = conn.responseCode
            val body = if (code == 200) String(conn.inputStream.readBytes(), Charset.forName(charset)) else null
            conn.disconnect()
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, referer, null,
                    code == 200, code, System.currentTimeMillis() - t0, body)
            }
            code to body
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "GET", url, referer, null,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            -1 to null
        }
    }

    /** 探测失败原因分类：连通性弹窗据此写清"为什么不通" */
    enum class ProbeErrorKind { NONE, DNS, TIMEOUT, SSL, REFUSED, IO, OTHER }

    /**
     * 一次连通性探测的结果。
     * @param code       HTTP 状态码；-1 表示连响应都没拿到（见 [errorKind]）
     * @param elapsedMs  从发起到拿到响应/抛出异常的耗时
     * @param message    异常摘要，UI 直接展示给用户
     */
    data class ProbeResult(
        val code: Int,
        val body: String?,
        val errorKind: ProbeErrorKind,
        val message: String?,
        val elapsedMs: Long
    ) {
        val responded: Boolean get() = code > 0
    }

    /**
     * 连通性探测专用 GET：与 [getWithStatus] 的区别是支持独立超时（弹窗里 13 个源并发探测，
     * 沿用行情层 10 秒会让用户等太久）并把异常按类型分类，供 UI 区分 DNS 失败/超时/SSL 握手失败等。
     * 判定"是否可达"由调用方决定（如 Yahoo 的 429 算可达、403 不算），这里只如实返回状态码。
     */
    fun probe(url: String, referer: String? = null, charset: String = "UTF-8",
              timeoutMs: Int = 5_000, label: String? = null): ProbeResult {
        val t0 = System.currentTimeMillis()
        val result = try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            if (referer != null) conn.setRequestProperty("Referer", referer)
            conn.setRequestProperty("Accept", "*/*")
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            val code = conn.responseCode
            val body = if (code == 200) {
                try { String(conn.inputStream.readBytes(), Charset.forName(charset)) } catch (_: Exception) { null }
            } else null
            conn.disconnect()
            val elapsed = System.currentTimeMillis() - t0
            ApiLogger.log(label ?: urlLabel(url), "PROBE", url, referer, null,
                code in 200..299, code, elapsed, body)
            ProbeResult(code, body, ProbeErrorKind.NONE, null, elapsed)
        } catch (e: Exception) {
            val kind = classifyError(e)
            val elapsed = System.currentTimeMillis() - t0
            ApiLogger.log(label ?: urlLabel(url), "PROBE", url, referer, null,
                false, -1, elapsed, e.message)
            ProbeResult(-1, null, kind, e.message ?: e.javaClass.simpleName, elapsed)
        }
        // 东财在部分网络下 IPv4 握手后被重置、IPv6 正常；与 get() 保持同一兜底，
        // 否则会出现"弹窗说东财不可达、面板却有数据"的矛盾结论
        if (result.code < 0 && supportsIpv6Fallback(url)) {
            val body = getViaIpv6(url, referer, charset, label, silent = false, timeoutMs, onFail = null)
            if (body != null) {
                return ProbeResult(200, body, ProbeErrorKind.NONE, null,
                    System.currentTimeMillis() - t0)
            }
        }
        return result
    }

    /** DELETE 请求（Supabase 等 REST 接口用），返回 Pair(statusCode, body)，网络异常时 -1 */
    fun delete(url: String, label: String? = null,
               headers: Map<String, String> = emptyMap(),
               silent: Boolean = false): Pair<Int, String?> {
        val t0 = System.currentTimeMillis()
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "DELETE"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.connectTimeout = TIMEOUT
            conn.readTimeout = TIMEOUT
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { String(it.readBytes(), Charsets.UTF_8) }
            conn.disconnect()
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "DELETE", url, null, null,
                    code in 200..299, code, System.currentTimeMillis() - t0, body)
            }
            code to body
        } catch (e: Exception) {
            if (!silent) {
                ApiLogger.log(label ?: urlLabel(url), "DELETE", url, null, null,
                    false, -1, System.currentTimeMillis() - t0, e.message)
            }
            -1 to e.message
        }
    }

    /** 读取响应头 Set-Cookie（雪球等需要先访问首页获取匿名令牌再调 API） */
    fun fetchSetCookies(url: String): List<String> = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", UA)
        conn.setRequestProperty("Accept", "*/*")
        conn.connectTimeout = TIMEOUT
        conn.readTimeout = TIMEOUT
        conn.instanceFollowRedirects = true
        conn.responseCode
        val out = conn.headerFields.entries
            .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
        conn.disconnect()
        out
    } catch (_: Exception) { emptyList() }

    private fun urlLabel(url: String): String {
        val path = try { java.net.URL(url).path } catch (_: Exception) { url }
        return path.substringAfterLast("/").substringBefore("?").ifEmpty { path }
    }
}
