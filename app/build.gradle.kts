import java.util.Properties
import java.io.FileInputStream
import org.gradle.api.tasks.testing.Test

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 读取本地签名口令（敏感信息不硬编码进构建脚本本体）
val keystorePropFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropFile.exists()) load(FileInputStream(keystorePropFile))
}
fun kprop(key: String, default: String): String =
    (keystoreProps.getProperty(key) ?: default).trim()

android {
    namespace = "com.moyue.comic"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.moyue.comic"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "1.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            storeFile = file(kprop("storeFile", "keystore/moyue-release.keystore"))
            storePassword = kprop("storePassword", "")
            keyAlias = kprop("keyAlias", "moyue")
            keyPassword = kprop("keyPassword", "")
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // 仅当口令已配置时才应用 release 签名，避免 fork 后无口令构建失败
            if (kprop("storePassword", "").isNotEmpty()) {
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
    // junrar 用 slf4j 打日志；Android 上给个 NOP 实现，避免启动刷警告
    runtimeOnly("org.slf4j:slf4j-nop:2.0.13")

    testImplementation("junit:junit:4.13.2")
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
