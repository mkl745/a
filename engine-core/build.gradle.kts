import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/*
 * Platform-independent build engine (no Android dependencies), so the exact same code is
 * exercised on a desktop JVM (see cli/Main.kt, scripts/host-test.sh) and inside the app.
 */
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.apksig)
    testImplementation(libs.junit)
}
