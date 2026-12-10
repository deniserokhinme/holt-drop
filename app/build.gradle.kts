plugins {
    id("com.android.application")
    id("com.google.protobuf")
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
        versionCode = 1
        versionName = "0.1.0"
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
}
