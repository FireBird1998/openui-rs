plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
}

// scripts/kotlin-check.sh generates the binding and builds the core, and
// passes where it put them. Run on their own, these defaults are where the
// script puts them with the default Cargo target folder.
val repo = rootDir.parentFile
val bindingDir = file(providers.gradleProperty("openui.bindingDir").getOrElse("$repo/target/kotlin-binding"))
val hostLibDir = file(providers.gradleProperty("openui.hostLibDir").getOrElse("$repo/target/debug"))

android {
    namespace = "dev.openui.compose"
    compileSdk = 36

    defaultConfig {
        // The floor the spec sets (#257): Android 14.
        minSdk = 34
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures { compose = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        named("main") {
            // The generated binding, every declaration internal
            // (scripts/kotlin-binding.py), and the core built for Android.
            kotlin.directories.add("$bindingDir/kotlin")
            jniLibs.directories.add("$bindingDir/jniLibs")
        }
        // Checks both test kinds run, on the JVM and on a device
        // (WarmWriterChecks): one source, so they can't drift apart.
        named("test") { kotlin.directories.add("src/sharedTest/kotlin") }
        named("androidTest") {
            kotlin.directories.add("src/sharedTest/kotlin")
            // LayoutCostProbe, a measure and not a check (#262's A/B), runs
            // only when asked: -Popenui.costProbe=true, on a quiet worker.
            if (providers.gradleProperty("openui.costProbe").orNull == "true") kotlin.directories.add("src/costProbe/kotlin")
        }
    }

    testOptions {
        unitTests.all { test ->
            // The JVM tests load the core built for this machine (a .dylib
            // on a Mac, a .so on Linux) through JNA, from this folder.
            val hostLib = fileTree(hostLibDir) { include("libopenui_ffi.dylib", "libopenui_ffi.so") }
            test.inputs.files(hostLib).withPropertyName("hostLib")
            test.systemProperty("jna.library.path", hostLibDir.path)
            test.testLogging { events("passed", "skipped", "failed") }
            // The recorded upstream fixtures the message and MCP tests read.
            val conformance = File(repo, "conformance")
            test.inputs.files(listOf("messages.json", "golden/messages.json", "golden/action-messages.json",
                "golden/mcp-results.jsonl").map { File(conformance, it) }).withPropertyName("conformance")
            test.systemProperty("openui.conformanceDir", conformance.path)
            test.doFirst {
                check(!hostLib.isEmpty) {
                    "no libopenui_ffi.dylib or libopenui_ffi.so in $hostLibDir: run scripts/kotlin-check.sh, " +
                        "or pass -Popenui.hostLibDir"
                }
            }
        }
    }
}

kotlin {
    // Every public declaration says so: the compiler refuses one that
    // doesn't, so nothing becomes public API by accident (the generated
    // binding is all internal; scripts/kotlin-binding.py).
    explicitApi()
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// Every library here is checked against the approved licences
// (licences.gradle.kts): what ships, and what only the tests use.
dependencies {
    implementation("androidx.compose.material3:material3:1.4.0")
    // Compose itself at the version material3 1.4.0 was released with,
    // so its parts don't mix 1.8 and 1.9.
    implementation("androidx.compose.foundation:foundation:1.9.0")
    implementation("androidx.compose.ui:ui:1.9.0")
    // LocalLifecycleOwner, for pausing queries with the screen (QueryLifecycle.kt):
    // the version Compose UI 1.9.0 already brings.
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    // UniFFI's Kotlin bindings call the core through JNA; its .aar carries
    // the Android builds of JNA's own native library. JNA is LGPL-2.1 or
    // Apache-2.0; this uses it under Apache-2.0.
    implementation("net.java.dev.jna:jna:5.17.0@aar")

    // The JVM tests: JNA's .jar carries its native library for desktop
    // systems, which the .aar doesn't.
    testImplementation("junit:junit:4.13.2")
    testImplementation("net.java.dev.jna:jna:5.17.0")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.9.0")
    // The empty activity the Compose test rule starts; debug builds only.
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.9.0")
}

// The licence check and its self-test: licences.gradle.kts.
apply(from = "licences.gradle.kts")

