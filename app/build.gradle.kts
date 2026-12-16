plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.traework2api"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.example.traework2api"
        minSdk = 24
        targetSdk = 36
        // 本地加缓存/密钥刷新补丁后单独占号：可与上游 0.4.53 区分，
        // 且 versionCode 递增，允许在「同签名」的旧包上直接覆盖升级。
        versionCode = 60
        versionName = "0.4.56"
    }

    // 固定签名的 debug 配置（可选）。
    //
    // 为什么需要：默认 debug 签名用的是构建机 `~/.android/debug.keystore`，
    // 换一台机器或该文件被重建，证书就变了，新包一律 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，
    // 只能卸载重装（丢账号与本地 Key）。把 keystore 放进 `keystore/` 后按固定口令读，
    // 只要文件不变，后续每次出包都能覆盖升级。
    //
    // 仓库里**不提交**这个文件（含私钥，见 .gitignore）：没有它就自动退回官方默认 debug 签名，
    // 构建不会失败。自己出长期测试包时建议生成一份长期保留。
    // ⚠️ 这是**调试用**身份，发布版请另建 release keystore，不要复用它。
    val stableKeystore = rootProject.file("keystore/traework2api-debug.jks")
    signingConfigs {
        if (stableKeystore.exists()) {
            create("stableDebug") {
                storeFile = stableKeystore
                storePassword = "traework2api"
                keyAlias = "traework2api"
                keyPassword = "traework2api"
            }
        }
    }

    buildTypes {
        debug {
            if (stableKeystore.exists()) signingConfig = signingConfigs.getByName("stableDebug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
