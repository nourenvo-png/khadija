plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.khadija.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.khadija.app"
        minSdk = 28
        targetSdk = 36
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Signing: if the repository has the secrets KHADIJA_KEYSTORE_B64 / KHADIJA_KEY_PASSWORD,
    // CI writes them to app/release.jks and every build installs as an update over the last one.
    // Without them the build is signed with a throwaway debug key.
    val ks = file("release.jks")
    val ksPass = System.getenv("KHADIJA_KEY_PASSWORD")
    signingConfigs {
        if (ks.exists() && !ksPass.isNullOrEmpty()) {
            create("khadija") {
                storeFile = ks
                storePassword = ksPass
                keyAlias = "khadija"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("khadija") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":lib"))
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    // Real org.json on the JVM (Android's copy is stubbed in unit tests)
    testImplementation(libs.org.json)
}
