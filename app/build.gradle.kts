// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Release signing. The keystore and its password live on server one only (tools/make-keystore.sh writes
// /home/one/Aditya/mcx-android-keys/release.jks and release.pass, both 0600). tools/gradle-on-one.sh mounts that
// directory read-only into the builder and names the files in these variables; the password itself is never put in
// an environment variable, a property or the repo. Without them a release build comes out unsigned.
val releaseKeystore: String? = System.getenv("TOSSI_MCX_KEYSTORE")?.takeIf { it.isNotBlank() }
val releasePasswordFile: String? = System.getenv("TOSSI_MCX_KEYSTORE_PASSWORD_FILE")?.takeIf { it.isNotBlank() }
val releaseKeyAlias: String = System.getenv("TOSSI_MCX_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "tossi-mcx"
val releaseSigning: Boolean = releaseKeystore != null && releasePasswordFile != null &&
    file(releaseKeystore).isFile && file(releasePasswordFile).isFile

android {
    namespace = "org.tossi.mcx"
    compileSdk = 35
    buildToolsVersion = "35.0.0" // the one installed in the builder image

    defaultConfig {
        applicationId = "org.tossi.mcx"
        minSdk = 30
        targetSdk = 35
        versionCode = 15
        versionName = "1.0.0"
    }

    signingConfigs {
        if (releaseSigning) {
            create("release") {
                val password = file(releasePasswordFile!!).readText().trim()
                storeFile = file(releaseKeystore!!)
                storeType = "PKCS12"
                storePassword = password
                keyAlias = releaseKeyAlias
                keyPassword = password // PKCS12: one password for the store and the key
            }
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
        release {
            isDebuggable = false
            isMinifyEnabled = false // v1: no shrinking
            isShrinkResources = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

if (!releaseSigning) {
    logger.info("TossiCore MCX: no release keystore given (TOSSI_MCX_KEYSTORE); release APKs are unsigned")
}

dependencies {
    implementation(project(":core"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.google.material) // XML theme Theme.Material3.DayNight.NoActionBar for the window
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.compose.ui.tooling)

    testImplementation(kotlin("test")) // the presentation mappers (plain Kotlin, no device needed)
}
