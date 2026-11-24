import java.util.Properties

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.0.21"
    id("org.jetbrains.intellij") version "1.17.4"
}

group = "com.stocklite"
version = "1.25.0"

// 本机发布凭据与开关放 local.properties（.gitignore 已忽略，不随仓库分发）
val localProperties = Properties().apply {
    val file = layout.projectDirectory.file("local.properties").asFile
    if (file.exists()) file.inputStream().use { load(it) }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.json:json:20240303")
    // 隐秘模式：中文标的名转拼音。原库 promeg/tinypinyin 只发布在 JitPack 不在 Central，
    // 用 Central 上的同源码镜像 io.github.biezhi:TinyPinyin（同为 com.github.promeg.pinyinhelper.Pinyin API）
    implementation("io.github.biezhi:TinyPinyin:2.0.3.RELEASE")

    // 并发持久化修复的回归测试：直接实例化 StockliteState / StockliteDataStore，
    // 用两个 store 指向同一临时目录模拟双 IDE 窗口，不依赖 IDE 容器。
    testImplementation("junit:junit:4.13.2")
}

intellij {
    version.set("2023.3")
    type.set("IC")
    downloadSources.set(false)
    plugins.set(listOf())
}

tasks {
    withType<JavaCompile> {
        sourceCompatibility = "17"
        targetCompatibility = "17"
    }
    withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile> {
        kotlinOptions.jvmTarget = "17"
    }
    patchPluginXml {
        sinceBuild.set("233")
        untilBuild.set("")
    }
    // 该任务有两个职责：检查插件新版本（会因代理拦截 GitHub 302 缺 Location 头抛 NPE），
    // 以及生成 runIde 必需的 coroutines-javaagent.jar。只关闭自更新检查、保留任务本身，
    // 否则 clean 删除 build/tmp 后 runIde 会因 agent jar 缺失而启动失败。
    initializeIntelliJPlugin {
        selfUpdateCheck.set(false)
    }
    // buildSearchableOptions 会启动沙箱 IDE 扫描设置项，容易因内存/环境崩溃（exit 3）。
    // 该任务仅影响"设置搜索"功能，对插件核心功能无影响，禁用后可正常构建和发布。
    buildSearchableOptions {
        enabled = false
    }
    // 固定签名器版本：联网解析 GitHub latest 时，部分代理环境取不到 Location 头会抛 NPE
    downloadZipSigner {
        version.set("0.1.45")
    }
    // 签名只在明确开启 SIGN_PLUGIN 时才启用（环境变量或 local.properties）。
    // 日常 buildPlugin 不签名，避免触发 downloadZipSigner 下载失败。
    // 发布前在 local.properties 配好 SIGN_PLUGIN=true 与 PUBLISH_TOKEN，直接 gradlew publishPlugin
    val signingEnabled = System.getenv("SIGN_PLUGIN") == "true" ||
        localProperties.getProperty("SIGN_PLUGIN") == "true"
    signPlugin {
        enabled = signingEnabled
        if (signingEnabled) {
            certificateChain.set(providers.fileContents(layout.projectDirectory.file("certificate.crt")).asText)
            privateKey.set(providers.fileContents(layout.projectDirectory.file("private.pem")).asText)
            password.set(providers.provider { "" })
        }
    }
    publishPlugin {
        token.set(System.getenv("PUBLISH_TOKEN") ?: localProperties.getProperty("PUBLISH_TOKEN") ?: "")
        // Marketplace 的 License 标注在插件后台网页设置（Publishing 页面），构建脚本无对应属性。
        // 源码链接由 plugin.xml 的 <vendor url="..."> 提供，发布后自动出现在插件页。
    }
}
