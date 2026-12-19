package com.stocklite.plugin.service

import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.EnvInfo
import com.stocklite.plugin.util.HttpUtil
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 云端备份服务：对接 feedback-relay 的 /api/rest/v1/backup 与 /backup/restore。
 * 设备通过匿名 `x-device-id`（state.backupDeviceId）识别，仅本机保存、不随备份迁移；
 * 恢复只需备份码，服务端不返回设备号。所有请求 silent，不进接口日志面板。
 */
object BackupService {

    private const val DEFAULT_RELAY_URL = "https://fb.fanshu.xyz/api"
    private const val TIMEOUT_MS = 20_000

    data class BackupInfo(
        val code: String = "",
        val schemaVersion: Int = 0,
        val pluginVersion: String = "",
        val sections: List<String> = emptyList(),
        val payloadSha256: String = "",
        val payloadBytes: Int = 0,
        val createdAt: String = "",
        val updatedAt: String = ""
    )

    data class RestoreData(val payload: JSONObject, val info: BackupInfo)

    sealed class Outcome<out T> {
        data class Success<T>(val value: T) : Outcome<T>()
        data class Failure(val status: Int, val error: String = "") : Outcome<Nothing>()
    }

    private fun baseUrl(): String =
        (System.getProperty("stocklite.backup.baseUrl")?.takeIf { it.isNotBlank() } ?: DEFAULT_RELAY_URL)
            .trimEnd('/')

    private fun deviceHeaders(id: String = deviceId()): Map<String, String> =
        mapOf("x-device-id" to id)

    /** 本机备份槽的设备标识；首访生成匿名 UUID 并持久化 */
    fun deviceId(): String {
        val state = StockliteState.getInstance()
        state.backupDeviceId.takeIf { it.isNotBlank() }?.let { return it }
        synchronized(this) {
            state.backupDeviceId.takeIf { it.isNotBlank() }?.let { return it }
            val id = UUID.randomUUID().toString()
            state.mutation { state.backupDeviceId = id }
            return id
        }
    }

    fun upload(payload: JSONObject, sections: Collection<String>): Outcome<BackupInfo> {
        val body = JSONObject()
            .put("schema_version", payload.optInt("schemaVersion", BackupPayloadCodec.SCHEMA_VERSION))
            .put("plugin_version", payload.optString("pluginVersion", EnvInfo.pluginVersion()))
            .put("sections", JSONArray().also { arr -> sections.forEach { arr.put(it) } })
            .put("payload", payload)
        val (code, resp) = HttpUtil.post(
            "${baseUrl()}/rest/v1/backup", body.toString(),
            timeoutMs = TIMEOUT_MS, label = "backup-upload",
            headers = deviceHeaders(), silent = true
        )
        if (code !in 200..299) return failure(code, resp)
        val backup = parseObject(resp)?.optJSONObject("backup")
            ?: return Outcome.Failure(code, "invalid_response")
        return Outcome.Success(infoOf(backup))
    }

    fun fetchInfo(): Outcome<BackupInfo?> {
        val (code, resp) = HttpUtil.getWithStatus(
            "${baseUrl()}/rest/v1/backup", label = "backup-info",
            headers = deviceHeaders(), silent = true
        )
        if (code != 200) return failure(code, resp)
        val root = parseObject(resp) ?: return Outcome.Failure(code, "invalid_response")
        if (!root.has("backup") || root.isNull("backup")) return Outcome.Success(null)
        val backup = root.optJSONObject("backup") ?: return Outcome.Success(null)
        return Outcome.Success(infoOf(backup))
    }

    fun restore(codeInput: String): Outcome<RestoreData> {
        val body = JSONObject().put("code", codeInput)
        val (code, resp) = HttpUtil.post(
            "${baseUrl()}/rest/v1/backup/restore", body.toString(),
            timeoutMs = TIMEOUT_MS, label = "backup-restore", silent = true
        )
        if (code !in 200..299) return failure(code, resp)
        val root = parseObject(resp) ?: return Outcome.Failure(code, "invalid_response")
        val payload = root.optJSONObject("payload") ?: return Outcome.Failure(code, "invalid_payload")
        val meta = root.optJSONObject("meta")?.let { infoOf(it) } ?: BackupInfo()
        return Outcome.Success(RestoreData(payload, meta))
    }

    fun deleteCloud(): Outcome<Boolean> {
        val (code, resp) = HttpUtil.delete(
            "${baseUrl()}/rest/v1/backup", label = "backup-delete",
            headers = deviceHeaders(), silent = true
        )
        if (code !in 200..299) return failure(code, resp)
        val root = parseObject(resp)
        return Outcome.Success(root?.optBoolean("deleted", true) ?: true)
    }

    private fun infoOf(o: JSONObject): BackupInfo = BackupInfo(
        code = o.optString("code", ""),
        schemaVersion = o.optInt("schema_version", 0),
        pluginVersion = o.optString("plugin_version", ""),
        sections = o.optJSONArray("sections")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> if (arr.isNull(i)) null else arr.optString(i, "") }
        } ?: emptyList(),
        payloadSha256 = o.optString("payload_sha256", ""),
        payloadBytes = o.optInt("payload_bytes", 0),
        createdAt = o.optString("created_at", ""),
        updatedAt = o.optString("updated_at", "")
    )

    private fun parseObject(text: String?): JSONObject? = try {
        if (text.isNullOrBlank()) null else JSONObject(text)
    } catch (_: Exception) {
        null
    }

    private fun failure(code: Int, body: String?): Outcome.Failure {
        val err = parseObject(body)?.optString("error", "") ?: ""
        return Outcome.Failure(code, err)
    }
}
