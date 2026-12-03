import java.util.Properties

rootProject.name = "stocklite-plugin"

// 项目在 OneDrive 同步目录下，build 产物被持续上传/扫描会拖慢构建。
// 本机可在 local.properties 配 BUILD_DIR 把构建目录挪到非同步盘；不配则沿用默认 build/。
// 必须在 settings 阶段设置：IntelliJ 插件在 apply 时就会按 buildDir 创建若干工作目录。
val localProperties = Properties().apply {
    val file = java.io.File(settingsDir, "local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
localProperties.getProperty("BUILD_DIR")?.takeIf { it.isNotBlank() }?.let { path ->
    gradle.rootProject {
        layout.buildDirectory.set(file(path))
    }
}
