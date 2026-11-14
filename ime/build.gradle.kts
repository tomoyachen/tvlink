// "TVLink 远程输入" — a tiny IME installed on the TV so the phone can commit any text (incl. Chinese)
// straight into the focused field. Plain Java so the APK stays a few KB. Bundled into :app's assets.
plugins {
    id("com.android.application")
}

android {
    namespace = "dev.tvlink.ime"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.tvlink.ime"
        minSdk = 21
        targetSdk = 36
        versionCode = 5
        versionName = "5"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}
