import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Az aláírókulcs NINCS a repóban. Helye: környezeti változó vagy ../keystore.properties (gitignore-olva).
val keyProps = Properties().apply {
    val f = file(System.getenv("LENCSE_KEYSTORE_PROPS") ?: "../keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "hu.szofi.lencse"
    compileSdk = 36

    defaultConfig {
        applicationId = "hu.szofi.lencse"
        minSdk = 33
        targetSdk = 36
        versionCode = 300
        versionName = "3.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        create("release") {
            if (keyProps.isNotEmpty()) {
                storeFile = file(keyProps.getProperty("storeFile"))
                storePassword = keyProps.getProperty("storePassword")
                keyAlias = keyProps.getProperty("keyAlias")
                keyPassword = keyProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keyProps.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/*.kotlin_module", "DebugProbesKt.bin") }
}

dependencies {
    // Google ML Kit vonalkódolvasó – a modell az appba van csomagolva, nem kell hozzá Play-letöltés
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
}
