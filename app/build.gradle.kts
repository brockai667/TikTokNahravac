plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "sk.brock.nahravac.hudba"
    compileSdk = 34

    defaultConfig {
        // Iný balík než pôvodný nahrávač, aby v mobile mohli byť obe appky naraz.
        applicationId = "sk.brock.nahravac.hudba"
        minSdk = 29
        targetSdk = 34
        versionCode = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionName = "0.1.0-hudba"
    }

    // Verejny "debug" kluc z povodnej appky (nie tajomstvo), aby sa nove verzie instalovali ako aktualizacia.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "pkcs12"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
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
    // Ziadne kniznice v appke (JSON = org.json z Androidu, siet = HttpURLConnection).
    testImplementation("junit:junit:4.13.2")
    // org.json z Androidu je v testoch prazdna atrapa, preto skutocna kniznica.
    testImplementation("org.json:json:20231013")
}
