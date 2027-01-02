plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.muzixy.clash"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.muzixy.clash"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.15"
        // 与 Clash-App/VERSION 同步；发布流水线从根目录 VERSION 注入。
        buildConfigField("String", "CORE_VERSION", "\"0.1.15\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 发布签名从 gradle 属性读取（CI 注入 -P 或 ~/.gradle/gradle.properties；不提交密钥）。
            // 未配置时 release 构建产出 unsigned APK，仅用于本地验证。
            val releaseStorePath = providers.gradleProperty("clash.release.store.file")
                .orElse(providers.gradleProperty("CLASH_RELEASE_STORE_FILE")).orNull
            if (!releaseStorePath.isNullOrBlank()) {
                signingConfigs {
                    create("release") {
                        storeFile = file(releaseStorePath)
                        storePassword = providers.gradleProperty("clash.release.store.password")
                            .orElse(providers.gradleProperty("CLASH_RELEASE_STORE_PASSWORD")).orNull ?: ""
                        keyAlias = providers.gradleProperty("clash.release.key.alias")
                            .orElse(providers.gradleProperty("CLASH_RELEASE_KEY_ALIAS")).orNull ?: ""
                        keyPassword = providers.gradleProperty("clash.release.key.password")
                            .orElse(providers.gradleProperty("CLASH_RELEASE_KEY_PASSWORD")).orNull ?: ""
                    }
                }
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

    buildToolsVersion = "35.0.0"
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")

    // S-A1 PoC：由 gomobile bind 生成的 Core AAR（构建前执行：
    //   gomobile bind -target=android/arm64,android/amd64 -androidapi=26 \
    //     -javapkg=com.muzixy.clashcore -o platforms/android/app/libs/clash-core.aar ./mobile
    // 产物不提交仓库，见 platforms/android/.gitignore）。
    implementation(files("libs/clash-core.aar"))
}

// 把共享 SPA（ui/dist）同步进 APK assets/public；App 首启复制到 filesDir/public 供 Core 本地服务托管。
val webDistDir = rootProject.file("../../ui/dist")
val webAssetsDir = layout.projectDirectory.dir("src/main/assets/public").asFile
val syncWebAssets by tasks.registering(Copy::class) {
    from(webDistDir)
    into(webAssetsDir)
    doLast {
        val version = rootProject.file("../../VERSION").takeIf { it.exists() }?.readText()?.trim().orEmpty()
        val newest = webDistDir.walkTopDown().filter { it.isFile }.maxOfOrNull { it.lastModified() } ?: 0L
        File(webAssetsDir, "revision.txt").writeText("$version-$newest")
    }
}
tasks.named("preBuild") {
    dependsOn(syncWebAssets)
}
