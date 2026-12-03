# SPDX-FileCopyrightText: 2026 TOSSI Foundation
# SPDX-License-Identifier: Apache-2.0

# TossiCore MCX: minify is off in v1 (app/build.gradle.kts). Rules for when it is turned on:
# keep the core client's public API and the platform adapters used from the manifest.
-keep class org.tossi.mcx.core.** { *; }
-keep class org.tossi.mcx.MainActivity { *; }
-keep class org.tossi.mcx.android.McxService { *; }
# Never keep source file names / line numbers in release builds.
-renamesourcefileattribute SourceFile
