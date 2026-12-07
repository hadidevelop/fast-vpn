plugins {
    // AGP 9 compiles Kotlin itself (built-in Kotlin); the Kotlin plugin is only put on the
    // classpath here to pin the Kotlin version, which the Compose compiler plugin must match.
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.android") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
}
