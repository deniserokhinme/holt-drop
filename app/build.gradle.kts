plugins {
    id("com.android.application")
    id("com.google.protobuf")
}

/**
 * Versions are year.minor.patch, as in Holt Web: 2026.1.0, 2026.1.1, 2026.2.0, then 2027.1.0.
 * The version code follows from it (2026.1.0 → 20260100), so only versionName is ever changed.
 */
fun versionCodeOf(name: String): Int {
    val (year, minor, patch) = name.split('.').map(String::toInt)
    require(minor in 0..99 && patch in 0..99) { "minor and patch go up to 99: $name" }
    return year * 10000 + minor * 100 + patch
}

android {
    namespace = "dev.erokhin.holt.drop"
    // Same platform as Holt Web.
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.erokhin.holt.drop"
        minSdk = 26
        targetSdk = 35
        versionName = "2026.1.3"
        versionCode = versionCodeOf(versionName!!)
    }

    // Release key from the environment (CI secrets, or exported locally): HOLT_KEYSTORE is the
    // path to the keystore. Same scheme as Holt Web.
    val keystore = System.getenv("HOLT_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { file(it) }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = keystore
                storePassword = System.getenv("HOLT_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("HOLT_KEY_ALIAS")
                keyPassword = System.getenv("HOLT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Without a release key it's signed with the debug key,
            // so `assembleRelease` gives an installable APK right away.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Unit tests run the pure-JVM protocol code (quickshare/, localsend/) on the computer.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    // The language is picked in the app (Settings → Language): every language has to be in it,
    // also if it's ever built as an app bundle.
    bundle {
        language {
            enableSplit = false
        }
    }
}

// Quick Share protobufs (from NearDrop, originally Chromium) -> Java lite classes.
protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:4.28.3"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    implementation("com.google.protobuf:protobuf-javalite:4.28.3")
    implementation("androidx.core:core-ktx:1.13.1")

    testImplementation("junit:junit:4.13.2")
    // The real org.json (android.jar only has stubs on the computer).
    testImplementation("org.json:json:20240303")
}
