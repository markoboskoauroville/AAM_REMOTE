plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersion = (project.findProperty("appVersion") as String? ?: "1").trim().toInt()

android {
    namespace = "com.mantra.aamremote"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mantra.aamremote"
        minSdk = 28
        targetSdk = 35
        versionCode = appVersion
        versionName = appVersion.toString()
        // the Mac's Tailscale name, from the repository secret AAM_TS_HOST (never in the source)
        buildConfigField("String", "TS_HOST", "\"${System.getenv("AAM_TS_HOST") ?: ""}\"")
    }

    System.getenv("DEBUG_KEYSTORE")?.let { ks ->
        signingConfigs.getByName("debug") {
            storeFile = file(ks); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName = "aam-remote-v$appVersion.apk"
        }
    }
    buildFeatures { buildConfig = true }
}
