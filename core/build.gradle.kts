// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

// :core - the TossiCore MCX client engine (SIP over TLS, SDP, TS 24.380 floor control, RTP/PCMU): pure Kotlin/JVM,
// no Android imports, so it is unit-tested and run against the real server on any JVM.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// The interop run against a live TossiCore MCX (IdMS + client SIP access):
//   gradle :core:interop --args="<idmsBaseUrl> <sipHost> <sipPort> <caPemPath> <credsFile> <groupUri>"
// or -PinteropArgs="..." (space-separated). Prints PASS/FAIL per step, never credentials or tokens; exit 0 only if all pass.
tasks.register<JavaExec>("interop") {
    group = "verification"
    description = "Runs the two-user MCX interop scenario against a live server."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.tossi.mcx.core.interop.InteropRunnerKt")
    (project.findProperty("interopArgs") as String?)?.let { args(it.trim().split(Regex("\\s+"))) }
}
