plugins {
    // AGP 9 has built-in Kotlin support; no separate Kotlin Android plugin.
    id("com.android.application") version "9.5.3" apply false
    // 0.10.0 is the first protobuf plugin release that supports AGP 9.
    id("com.google.protobuf") version "0.10.0" apply false
}
