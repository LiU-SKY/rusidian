// Rusidian 워치 (Galaxy Watch / Wear OS): press the side button twice, speak,
// and the memo's schedules and to-dos go to Rusidian on the phone.
// See docs/WATCH.md. Built on its own: ./gradlew :wear:assembleRelease

import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Same signing key as the phone app (app/build.gradle.kts): the Wear OS Data
// Layer only connects apps with the same package name AND the same key.
val keystoreProperties = Properties().apply {
    val propFile = rootProject.file("keystore.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}
// The phone app's version, when tauri has written it.
val tauriProperties = Properties().apply {
    val propFile = rootProject.file("app/tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

android {
    compileSdk = 37
    namespace = "com.rusidian.wear"
    defaultConfig {
        // Must equal the phone app's applicationId (Data Layer pairing).
        applicationId = "com.rusidian.app"
        // Wear OS 3; recognizing a recorded file needs Wear OS 4 (API 33),
        // older watches use the system voice input instead.
        minSdk = 30
        targetSdk = 36
        versionCode = tauriProperties.getProperty("tauri.android.versionCode", "1").toInt()
        versionName = tauriProperties.getProperty("tauri.android.versionName", "1.0")
    }
    signingConfigs {
        if (keystoreProperties.containsKey("storeFile")) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }
    // Shared with the phone app: extraction, transcription, the watch↔phone link.
    sourceSets["main"].java.srcDir("../shared/java")
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    // Opens Rusidian on the phone when a memo starts streaming there (PhoneStream).
    implementation("androidx.wear:wear-remote-interactions:1.1.0")
    testImplementation("junit:junit:4.13.2")
}
