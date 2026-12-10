import org.gradle.api.tasks.PathSensitivity

plugins { id("com.android.application") }

kotlin {
    compilerOptions {
        // AGP 9 内置 Kotlin 用 compilerOptions 取代 android.kotlinOptions。
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
    }
}

val forkRelease = providers.gradleProperty("ledgerFork").orNull == "true"
val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi in listOf("arm64-v8a", "x86_64")) { "Unsupported ledger ABI" }

// 关于页的更新日志与发布脚本共用 .github/FORK_RELEASE_NOTES.md，只取当前版本小节。
// 用 fileContents 声明文件输入，配置缓存能正确跟踪发行说明的变化。
val releaseNotesText = providers.fileContents(
    rootProject.layout.projectDirectory.file(".github/FORK_RELEASE_NOTES.md")
).asText

fun releaseNotesLiteral(version: String): String {
    val lines = releaseNotesText.orNull?.lines() ?: return "\"\""
    val start = lines.indexOfFirst { it.trim() == "## 花有谱 $version" }
    if (start < 0) return "\"\""
    // 标题和条目之间通常空一行，从第一条列表项开始，遇到空行结束。
    val section = lines.drop(start + 1)
    val first = section.indexOfFirst { it.startsWith("- ") }
    if (first < 0) return "\"\""
    val notes = section.drop(first).takeWhile { it.startsWith("- ") }
        .map { it.removePrefix("- ").replace("**", "").replace(Regex("\\s+"), " ").trim() }
        .filter { it.isNotEmpty() }
        .take(6)
        .map { it.take(120) }
    // 条目用 Java 的 \u001F 转义连接，运行时再切开；引号和反斜杠需转义才能成为合法字面量。
    val body = notes.joinToString("\\u001F") { it.replace("\\", "\\\\").replace("\"", "\\\"") }
    return "\"$body\""
}

val webProtectionDirectory = rootProject.layout.projectDirectory.dir("tools/web-protection")
val installReleaseWebTools = tasks.register<Exec>("installReleaseWebTools") {
    description = "Installs the locked, build-time-only JavaScript protection tool."
    inputs.files(webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"))
    outputs.dir(webProtectionDirectory.dir("node_modules"))
    workingDir(webProtectionDirectory)
    if (System.getProperty("os.name").startsWith("Windows")) {
        commandLine("cmd", "/c", "npm.cmd", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    } else {
        commandLine("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund")
    }
}

// PrepareLedgerAssets 已迁到 buildSrc：Gradle 9 不允许实例化脚本内定义的任务类。
android {
    namespace = "net.ankio.ledger"
    compileSdk = 37
    // Keep the fixed Chinese interface available even when installed on an English device.
    bundle { language { enableSplit = false } }
    defaultConfig {
        applicationId = "net.ankio.ledger"
        minSdk = 30
        targetSdk = 36
        // Fork 与官方共用同一套版本号格式，只有更新渠道不同。
        val versionNameValue = if (forkRelease) "0.5.151" else "0.5.114"
        versionCode = if (forkRelease) 158 else 120
        versionName = versionNameValue
        // 更新源随发行渠道固定，避免 fork 包误拉取官方签名的安装包。
        buildConfigField("String", "UPDATE_REPOSITORY", if (forkRelease) "\"zxbdzh/huayoupu-ledger\"" else "\"\"")
        // 关于页展示当前版本更新日志；与发布脚本读同一份发行说明，缺失时留空即可。
        buildConfigField("String", "RELEASE_NOTES", releaseNotesLiteral(versionNameValue))
        buildConfigField("String", "LOCAL_OCR_ENGINE", "\"paddle-v6-tiny\"")
        buildConfigField("String", "LOCAL_OCR_LABEL", "\"PaddleOCR V6 Tiny\"")
        testInstrumentationRunner = providers.gradleProperty("ledgerTestRunner").getOrElse("androidx.test.runner.AndroidJUnitRunner")
        ndk { abiFilters += ledgerAbi }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // jvmTarget 已在顶部 kotlin.compilerOptions 设置，默认跟随 targetCompatibility。
    buildFeatures { buildConfig = true }
    // ADK 经 google-auth-library 带入多个 jar，各自带 META-INF/INDEX.LIST 等非运行时元数据，
    // 打包时会因路径重复而失败；这些文件对 APK 运行无意义，统一排除。
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/*.kotlin_module")
        }
    }
    // Every variant consumes one generated copy: no duplicate asset overlays and no source rewriting.
    sourceSets.getByName("main").assets.directories.clear()
    if (forkRelease) {
        // 只有 fork 发行渠道需要联网检查和调用系统安装器。
        listOf("debug", "release").forEach { sourceSets.getByName(it).manifest.srcFile("src/fork/AndroidManifest.xml") }
    }
    buildTypes {
        debug {
            // 调试包允许明文 HTTP，便于连接本机或局域网服务；发布包保持系统默认禁止。
            manifestPlaceholders["cleartextTraffic"] = "true"
        }
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["cleartextTraffic"] = "false"
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

androidComponents {
    onVariants { variant ->
        val protected = variant.buildType == "release"
        val assetsTask = tasks.register<PrepareLedgerAssets>("prepare${variant.name.replaceFirstChar { it.uppercase() }}LedgerAssets") {
            sourceAssets.set(layout.projectDirectory.dir("src/main/assets"))
            protectionTools.set(webProtectionDirectory)
            protectionSources.from(webProtectionDirectory.file("prepare-assets.cjs"),
                rootProject.file("LICENSE"),
                webProtectionDirectory.file("package.json"), webProtectionDirectory.file("package-lock.json"),
                webProtectionDirectory.file("LICENSE.javascript-obfuscator.BSD"))
            protectJavaScript.set(protected)
            targetAbi.set(ledgerAbi)
            runtimeCoordinates.set(providers.provider {
                configurations.getByName("${variant.name}RuntimeClasspath").incoming.resolutionResult.allComponents
                    .mapNotNull { it.moduleVersion?.let { id -> "${id.group}:${id.name}:${id.version}" } }.distinct()
            })
            v6Inputs.from(rootProject.file("scripts/prepare-ledger-v6-assets.py"),
                rootProject.file("third_party/ocr-runtime/config/upstream-lock.json"), rootProject.file("third_party/ocr-runtime/config/ledger-v6-runtime-lock.json"),
                rootProject.fileTree("third_party/ocr-runtime/licenses"),
                rootProject.fileTree(".tools/ocr-ab/sdk/src/main"), rootProject.file(".tools/ocr-ab/sdk/LICENSE"),
                rootProject.file(".tools/ocr-ab/sdk/proguard-rules.pro"),
                rootProject.fileTree(".tools/ocr-ab/v6-assets"), rootProject.fileTree(".tools/ocr-native") { include("*-$ledgerAbi.aar") })
            outputDirectory.set(layout.buildDirectory.dir("generated/ledgerAssets/${variant.name}"))
            if (protected) dependsOn(installReleaseWebTools)
        }
        variant.sources.assets?.addGeneratedSourceDirectory(assetsTask, PrepareLedgerAssets::outputDirectory)
    }
}
dependencies {
    implementation(project(":core"))
    implementation(project(":paddle-ocr-sdk"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // 助手用严格 JSON 校验工具参数，沿用运行时已解析的 Gson 版本。
    implementation("com.google.code.gson:gson:2.12.1")
    // WebDAV 需要 PROPFIND 等 HttpURLConnection 不支持的请求方法；版本与 ADK 传递依赖保持一致。
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    // 评估用：ADK Kotlin Android 核心与 OpenAI 兼容接入，验证依赖树能否在 AGP 9 下解析。
    implementation("com.google.adk:google-adk-kotlin-core-android:1.7.0") {
        // kxml2 与 Android 平台内置的 org.xmlpull.v1 / KXmlParser 重复，R8 会报 library/program class 冲突。
        exclude(group = "net.sf.kxml", module = "kxml2")
    }
    implementation("com.google.adk:google-adk-kotlin-integrations-openai-android:1.7.0") {
        exclude(group = "net.sf.kxml", module = "kxml2")
    }
    testImplementation("junit:junit:4.13.2")
    // Android 单元测试里的 org.json 是桩实现，视觉 AI 解析测试需要真实 JSON。
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

// WebAssetGuardsTest 直接读 assets 做静态检查。不把目录声明成输入，
// Gradle 会认为「只改了资源」的测试是 UP-TO-DATE 直接跳过，守卫就成了假绿。
tasks.withType<Test>().configureEach {
    inputs.dir("src/main/assets/web")
        .withPropertyName("webAssets")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
