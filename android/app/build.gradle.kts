import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
    id("com.github.triplet.play")
}

// Release signing config, first match wins:
//   1. android/signing.properties (gitignored, per checkout)
//   2. ~/.garagedoor/android-signing.properties (shared between release machines, next to the OTA key)
//   3. KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD env vars
// A relative storeFile is resolved against the properties file's folder, so the same
// ~/.garagedoor/ folder works unchanged on Windows and Linux.
val signingPropsFile: File? = listOf(
    rootProject.file("signing.properties"),
    File(System.getProperty("user.home"), ".garagedoor/android-signing.properties"),
).firstOrNull { it.isFile }

val signingProps = Properties().apply {
    signingPropsFile?.inputStream()?.use { load(it) }
}

fun signingValue(propKey: String, envKey: String): String? =
    signingProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }

fun resolveStoreFile(path: String): File {
    val f = File(path)
    if (f.isAbsolute) return f
    val base = if (signingProps.getProperty("storeFile").isNullOrBlank()) rootProject.projectDir
    else signingPropsFile!!.parentFile
    return File(base, path)
}

// Where the app looks for newer APKs (published by scripts/release-android.sh).
val updateManifestUrl = providers.gradleProperty("updateManifestUrl")
    .orElse("https://rainbowgarage-v2.web.app/apk/latest.json")

// Where the app looks up the latest published firmware (ota/<board>/version.json, from scripts/release-firmware.sh).
val otaBaseUrl = providers.gradleProperty("otaBaseUrl")
    .orElse("https://rainbowgarage-v2.web.app/ota")

android {
    namespace = "com.garagedoor.v2"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.garagedoor.v2"
        minSdk = 26
        targetSdk = 36
        versionCode = 19
        versionName = "2.0.17"

        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"${updateManifestUrl.get()}\"")
        buildConfigField("String", "OTA_BASE_URL", "\"${otaBaseUrl.get()}\"")
        // The in-app updater installs APKs from GitHub releases; the Play build leaves updates to Play.
        buildConfigField("boolean", "SELF_UPDATE", "true")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        val storePath = signingValue("storeFile", "KEYSTORE_FILE")
        val storePass = signingValue("storePassword", "KEYSTORE_PASSWORD")
        val alias = signingValue("keyAlias", "KEY_ALIAS")
        val keyPass = signingValue("keyPassword", "KEY_PASSWORD")
        if (storePath != null && storePass != null && alias != null && keyPass != null) {
            create("release") {
                storeFile = resolveStoreFile(storePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            ndk {
                debugSymbolLevel = "SYMBOL_TABLE"
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfigs.findByName("release")?.let {
                signingConfig = it
            }
        }
        debug {
            isMinifyEnabled = false
        }
        // Google Play build (bundlePlay): release minus the self-updater. Android Auto only lists
        // Car App Library apps installed from Play, and Play doesn't allow apps to update themselves.
        // src/play/AndroidManifest.xml drops REQUEST_INSTALL_PACKAGES.
        create("play") {
            initWith(getByName("release"))
            buildConfigField("boolean", "SELF_UPDATE", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// Google Play Developer API upload (Gradle Play Publisher).
// Service account JSON lookup order:
//   1. PLAY_SERVICE_ACCOUNT_JSON env var (file path)
//   2. android/play-publisher.json (gitignored, per checkout)
//   3. ~/.garagedoor/play-publisher.json (shared across release machines)
val playCredsFile: File? = listOfNotNull(
    System.getenv("PLAY_SERVICE_ACCOUNT_JSON")?.takeIf { it.isNotBlank() }?.let(::File),
    rootProject.file("play-publisher.json"),
    File(System.getProperty("user.home"), ".garagedoor/play-publisher.json"),
).firstOrNull { it.isFile }

play {
    if (playCredsFile != null) {
        serviceAccountCredentials.set(playCredsFile)
    }
    track.set(providers.gradleProperty("playTrack").orElse("internal"))
    releaseStatus.set(com.github.triplet.gradle.androidpublisher.ReleaseStatus.COMPLETED)
    defaultToAppBundles.set(true)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Firebase Auth + Realtime Database
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-database")

    // Google Sign-In via Android Credential Manager
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")

    // Local LAN HTTP + JSON + Coroutines
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")

    // Android Auto (Car App Library)
    implementation("androidx.car.app:app:1.4.0")

    // Unit Tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
