package com.stocklite.plugin.util

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.extensions.PluginId

/** 插件运行环境信息：插件版本、系统与 IDE 版本。使用统计与意见反馈共用。 */
object EnvInfo {

    private const val PLUGIN_ID = "com.stocklite.plugin"

    fun pluginVersion(): String = runCatching {
        PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))?.version
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

    fun osName(): String =
        System.getProperty("os.name")?.trim()?.take(24).orEmpty().ifBlank { "unknown" }

    /** IDE 产品代码，如 IC / IU / WS / PY / GO */
    fun ideProduct(): String = runCatching {
        ApplicationInfo.getInstance().build.productCode
    }.getOrNull()?.trim()?.take(16).orEmpty().ifBlank { "unknown" }

    fun ideBuild(): String = runCatching {
        ApplicationInfo.getInstance().build.asString()
    }.getOrNull()?.take(32).orEmpty()
}
