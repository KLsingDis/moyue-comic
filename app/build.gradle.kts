import java.util.Properties
import java.io.FileInputStream
import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 签名口令来源优先级：环境变量 > keystore.properties > 空（产出未签名包，Fork 可直接构建）
// 环境变量名见 AGENTS.md「发版与签名」；口令永不入库。
val keystorePropFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropFile.exists()) load(FileInputStream(keystorePropFile))
}
fun envOrProp(envName: String, propKey: String, default: String): String =
    (System.getenv(envName) ?: keystoreProps.getProperty(propKey) ?: default).trim()
fun kprop(key: String, default: String): String =
    (keystoreProps.getProperty(key) ?: default).trim()

// 密钥文件查找顺序：环境变量 → 仓库内 app/keystore → 用户主目录 ~/keys
fun releaseKeystoreFile(): File {
    val candidates = listOfNotNull(
        System.getenv("MOYUE_RELEASE_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { file(it) },
        file(kprop("storeFile", "keystore/moyue-release.keystore")),
        File(System.getProperty("user.home"), "keys/moyue-release.keystore")
    )
    return candidates.firstOrNull { it.exists() } ?: candidates[1]
}

android {
    namespace = "com.moyue.comic"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.moyue.comic"
        minSdk = 24
        targetSdk = 34
        versionCode = 18
        versionName = "1.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = releaseKeystoreFile()
            storePassword = envOrProp("MOYUE_RELEASE_STORE_PASSWORD", "storePassword", "")
            keyAlias = envOrProp("MOYUE_RELEASE_KEY_ALIAS", "keyAlias", "moyue")
            keyPassword = envOrProp("MOYUE_RELEASE_KEY_PASSWORD", "keyPassword", "")
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            // 调试包必须换包名。debug 变体用 SDK 的 debug.keystore 签名，和正式证书
            // d9ba8894… 不是同一张；一旦同包名装进设备，之后的正式包永远
            // INSTALL_FAILED_UPDATE_INCOMPATIBLE（「签名不一致」）。
            // 加后缀后两者能共存，adb 装调试包不会再污染正式包。
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 仅当口令已配置时才应用 release 签名，避免 fork 后无口令构建失败
            if (envOrProp("MOYUE_RELEASE_STORE_PASSWORD", "storePassword", "").isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        // UI 全部用 Kotlin 代码构建，不依赖 XML 布局与 ViewBinding
        viewBinding = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // SAF 单目录：DocumentFile 树遍历
    implementation("androidx.documentfile:documentfile:1.0.1")

    // CBR / RAR 解码（纯 Java，不落地解压）
    implementation("com.github.junrar:junrar:7.5.5")
    // 7Z / CB7 流式解码
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation("org.tukaani:xz:1.9")
    // junrar 用 slf4j 打日志；Android 上给个 NOP 实现，避免启动刷警告
    runtimeOnly("org.slf4j:slf4j-nop:2.0.13")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.5.0")
}

// 真文件集成测试：样本目录用 -PsamplesDir=... 指定，默认 ./samples
tasks.withType<Test>().configureEach {
    systemProperty("samplesDir", (project.findProperty("samplesDir") as String?) ?: "./samples")
    maxHeapSize = "1g"
    testLogging {
        showStandardStreams = true
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
