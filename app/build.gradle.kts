import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing. The key never lives in the repo:
//  - locally:  ~/.avma-signing/keystore.properties  (storeFile, storePassword, keyAlias, keyPassword)
//  - CI:       env AVMA_KEYSTORE (path), AVMA_STORE_PASSWORD, AVMA_KEY_ALIAS, AVMA_KEY_PASSWORD
// With neither, the build falls back to the debug key (fine for trying it out, but such an APK
// can't update an APK signed with the real key).
val signingProps = Properties().apply {
    val f = File(System.getProperty("user.home"), ".avma-signing/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun sign(key: String, env: String): String? = System.getenv(env) ?: signingProps.getProperty(key)

android {
    namespace = "ge.avma.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "ge.avma.launcher"
        minSdk = 26
        targetSdk = 35
        versionCode = (project.findProperty("verCode") as String?)?.toInt() ?: 1
        versionName = (project.findProperty("verName") as String?) ?: "1.0.0"
        manifestPlaceholders["cleartext"] = (project.findProperty("cleartext") as String?) ?: "false"
    }

    signingConfigs {
        val store = sign("storeFile", "AVMA_KEYSTORE")
        if (store != null) {
            create("release") {
                storeFile = file(store)
                storePassword = sign("storePassword", "AVMA_STORE_PASSWORD")
                keyAlias = sign("keyAlias", "AVMA_KEY_ALIAS")
                keyPassword = sign("keyPassword", "AVMA_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
    implementation("com.google.zxing:core:3.5.3")
}
