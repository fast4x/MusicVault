import com.android.build.api.dsl.ApplicationExtension

plugins {
    id("com.android.application")
    id("com.chaquo.python")
    id("org.jetbrains.kotlin.plugin.compose")
}

// =============================================================================
// FIRMA RELEASE IN CI (tecnica della proforma build-release.yml di RiTune):
//   1. il workflow GitHub Actions decodifica il keystore dai secrets in
//      $RUNNER_TEMP/keystore/MusicVaultKeystore.jks (mai nel workspace; rimosso
//      dopo la build con if: always());
//   2. passa le credenziali alla build via variabili d'ambiente:
//        SIGNING_STORE_FILE      -> percorso del keystore decodificato
//        SIGNING_STORE_PASSWORD  -> password del keystore (secret KEYSTORE_PASSWORD)
//        SIGNING_KEY_ALIAS       -> alias della chiave    (secret KEY_ALIAS)
//        SIGNING_KEY_PASSWORD    -> password della chiave (secret KEY_PASSWORD)
// Il signingConfig "ciRelease" qui sotto legge ESATTAMENTE quelle variabili:
// in CI l'APK release esce firmato; in locale (env assenti) nessun
// signingConfig viene creato e la release resta unsigned come prima.
// =============================================================================
val ciStoreFile = System.getenv("SIGNING_STORE_FILE")
val ciStorePassword = System.getenv("SIGNING_STORE_PASSWORD")
val ciKeyAlias = System.getenv("SIGNING_KEY_ALIAS")
val ciKeyPassword = System.getenv("SIGNING_KEY_PASSWORD")

extensions.configure<ApplicationExtension> {

    namespace = "com.musicvault.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.musicvault.app"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "0.0.1"

        // Allineamento ABI: Python 3.13 (Chaquopy) e' 64-bit only.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // Fail-fast esplicito (filosofia della proforma: mai in silenzio): se le
    // env di firma sono parzialmente impostate o il keystore non esiste, la
    // configurazione Gradle muore subito con messaggio chiaro.
    if (ciStoreFile != null) {
        require(ciStorePassword != null && ciKeyAlias != null && ciKeyPassword != null) {
            "Firma release CI incompleta: impostare TUTTE le variabili " +
                "SIGNING_STORE_FILE, SIGNING_STORE_PASSWORD, SIGNING_KEY_ALIAS, SIGNING_KEY_PASSWORD"
        }
        require(file(ciStoreFile).exists()) {
            "Firma release CI: keystore non trovato: $ciStoreFile"
        }
    }

    signingConfigs {
        if (ciStoreFile != null) {
            create("ciRelease") {
                storeFile = file(ciStoreFile)
                storePassword = ciStorePassword
                keyAlias = ciKeyAlias
                keyPassword = ciKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Firma CI: con le env impostate (workflow) l'APK esce firmato;
            // senza env (build locale) resta unsigned, come prima della patch.
            if (ciStoreFile != null) {
                signingConfig = signingConfigs.getByName("ciRelease")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    androidComponents {
        onVariants { variant ->
            variant.outputs.forEach { output ->
                if (output is com.android.build.api.variant.impl.VariantOutputImpl) {
                    output.outputFileName = "MusicVault-${output.baseName}-${variant.outputs.first().versionName.orNull}.apk"
                }
            }
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.13"
        pip {
            install("yt-dlp")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")

    // Tema XML DayNight (Theme.MusicVault) usato dal manifest
    implementation("com.google.android.material:material:1.12.0")

    // UI Jetpack Compose
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.ui:ui:1.11.2")
    implementation("androidx.compose.foundation:foundation:1.11.2")
    implementation("androidx.compose.material3:material3:1.4.0")
}
