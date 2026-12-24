plugins {
    id("com.android.application")
}

android {
    buildFeatures {
        buildConfig = true
    }
    namespace = "com.ashiqe.voicebeam"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ashiqe.voicebeam"
        minSdk = 26
        targetSdk = 36
        versionCode = 36
        versionName = "1.7.11"
    }

    // One fixed key for every build. Android only replaces an installed app when the signing
    // key matches, so a per-run key forced an uninstall (and a lost pairing) after each build.
    signingConfigs {
        getByName("debug") {
            storeFile = file("keystore/voicebeam-debug.jks")
            storePassword = "voicetopc"
            keyAlias = "voicetopc"
            keyPassword = "voicetopc"
        }
        // Release builds MUST be signed with a private keystore supplied via CI secrets.
        // Never fall back to the committed debug key: it is public, so any APK signed with it
        // could masquerade as an official update and pass the phone's signing-cert check.
        // Only configure when the keystore is present; the taskGraph guard below fails closed
        // for release tasks while leaving local `assembleDebug` free of any keystore need.
        create("release") {
            val storeFilePath = System.getenv("KEYSTORE_FILE")
            // CI restores the keystore to android-app/app/keystore/ and passes a path relative
            // to the Gradle root (android-app/), not to this module directory (android-app/app/).
            val candidate = if (!storeFilePath.isNullOrBlank()) rootProject.file(storeFilePath) else null
            if (candidate != null && candidate.exists()) {
                storeType = "PKCS12"
                storeFile = candidate
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // Fail closed for release builds when the private keystore is absent. Local debug builds
    // and tests never need a keystore, so this guard only fires for release packaging tasks.
    gradle.taskGraph.whenReady {
        val wantsRelease = allTasks.any { it.name.contains("Release", ignoreCase = true) &&
            (it.name.startsWith("assemble") || it.name.startsWith("package") || it.name.startsWith("bundle")) }
        if (wantsRelease && signingConfigs.getByName("release").storeFile == null) {
            throw GradleException(
                "Release signing requires a private keystore: set KEYSTORE_FILE, KEYSTORE_PASSWORD, " +
                    "KEY_ALIAS and KEY_PASSWORD (restored from GitHub Secrets in CI). " +
                    "Refusing to build a release APK signed with the committed public debug key."
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}

