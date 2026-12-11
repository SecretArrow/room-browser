import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktlint)
}

// The release workflow passes the tag it is publishing (v1.0.95) through
// RB_VERSION_NAME, so an APK's filename, the versionName the phone reports and
// the About screen all name the release they came from.  Without it every
// release shipped "1.0.0": the files collided in a downloads folder, and a
// build could not be told apart from any other in Android's app info.  A local
// build keeps the fallback.
val baseVersionName =
    System.getenv("RB_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.0.0"
// CI produces incrementing version codes per pipeline run (spec section 57);
// local builds fall back to 1.
val ciBuildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
val baseVersionCode = if (ciBuildNumber > 0) ciBuildNumber else 1

// Keeps every release permanently above the `200000 + tag` band the Quick APK
// workflow used to stamp, so an APK installed from that workflow can never
// outrank a published release again. Forward-only: published codes are ~400000.
val releaseCodeBase = 1_000_000

android {
    namespace = "com.roombrowser"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "com.roombrowser"
        minSdk = 28
        targetSdk = 35
        versionCode = releaseCodeBase + baseVersionCode
        versionName = baseVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    // ABI-split release builds (spec section 57).
    // RB_RELEASE_ABIS (comma-separated, e.g. "arm64-v8a,armeabi-v7a")
    // narrows the split set — the CI release job uses it to focus the
    // shippable artifacts on real-device ARM ABIs. Unset (local + all other
    // CI jobs): the full split set + universal, exactly as before.
    // RB_UNIVERSAL_APK=true — set ONLY by the release job — adds the
    // universal APK back on top of a focused split set, so every release
    // ships one install-everywhere file next to the per-ABI APKs while the
    // quality job's focused-set check (no universal/x86 in a focused
    // build) keeps holding for every non-release job.
    splits {
        abi {
            isEnable = true
            reset()
            val focusAbis = System.getenv("RB_RELEASE_ABIS")
                ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            if (focusAbis.isNullOrEmpty()) {
                include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            } else {
                include(*focusAbis.toTypedArray())
            }
            isUniversalApk = focusAbis.isNullOrEmpty() ||
                System.getenv("RB_UNIVERSAL_APK") == "true"
        }
    }

    // Per-ABI output naming + distinct version codes (modern Variant API).
    androidComponents {
        onVariants { variant ->
            val buildTypeName = variant.buildType ?: "release"
            variant.outputs.forEach { output ->
                val impl = output as? VariantOutputImpl ?: return@forEach
                val abi = impl.filters.firstOrNull()?.identifier
                val abiRank = when (abi) {
                    "arm64-v8a" -> 4
                    "armeabi-v7a" -> 3
                    "x86_64" -> 2
                    "x86" -> 1
                    // No ABI filter = the universal APK: it ranks BELOW every
                    // per-ABI code, so a universal install can always be
                    // upgraded by a per-ABI build of the same release.
                    else -> 0
                }
                impl.versionCode.set(abiRank * 100_000 + releaseCodeBase + baseVersionCode)
                impl.outputFileName.set(
                    "room-browser-v$baseVersionName-${abi ?: "universal"}-$buildTypeName.apk"
                )
            }
        }
    }

    val envKeystore = providers.environmentVariable("ROOMBROWSER_KEYSTORE").orNull
    val envStorePassword = providers.environmentVariable("ROOMBROWSER_STORE_PASSWORD").orNull
    val envKeyAlias = providers.environmentVariable("ROOMBROWSER_KEY_ALIAS").orNull
    val envKeyPassword = providers.environmentVariable("ROOMBROWSER_KEY_PASSWORD").orNull

    signingConfigs {
        if (envKeystore != null && envStorePassword != null && envKeyAlias != null && envKeyPassword != null) {
            create("releaseFromEnv") {
                storeFile = file(envKeystore)
                storePassword = envStorePassword
                keyAlias = envKeyAlias
                keyPassword = envKeyPassword
                // Stated rather than inherited: AGP's default here is v2
                // alone. v1 is the JAR signature third-party installers still
                // read, v3 is the scheme Android 9+ prefers, and v4 only
                // writes a .idsig sidecar that nothing here ships.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = false
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signing configuration comes from environment variables —
            // no secrets are ever committed to Git (spec section 58).
            // RB_UNSIGNED_RELEASE=true (CI release job) attaches NO signing
            // config: the APKs come out UNSIGNED for manual signing with the
            // production keystore (the interim policy until the passphrase
            // is provided). Local dev builds keep the debug-key fallback so
            // they remain installable.
            //
            // WHY THIS IS PRINTED: an APK that comes out unsigned, or signed
            // with the debug key, is indistinguishable from a correct build
            // until someone checks the certificate — so the decision this
            // block makes is stated in the log, every build, rather than left
            // to be inferred from the artifact.
            val fromEnv = signingConfigs.findByName("releaseFromEnv")
            val unsignedRelease = System.getenv("RB_UNSIGNED_RELEASE") == "true"
            logger.lifecycle(
                "release signing: unsignedRelease=$unsignedRelease " +
                    "keystore=${envKeystore ?: "<unset>"} " +
                    "alias=${if (envKeyAlias.isNullOrBlank()) "<unset>" else envKeyAlias} " +
                    "storePassword=${if (envStorePassword.isNullOrBlank()) "<unset>" else "set"} " +
                    "keyPassword=${if (envKeyPassword.isNullOrBlank()) "<unset>" else "set"} " +
                    "-> ${if (unsignedRelease) "UNSIGNED" else (fromEnv?.name ?: "debug")}"
            )
            if (!unsignedRelease) {
                signingConfig = fromEnv ?: signingConfigs.getByName("debug") // dev fallback only
            }
        }
        create("benchmark") {
            isDebuggable = false
            signingConfig = signingConfigs.findByName("releaseFromEnv")
                ?: signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
            proguardFiles("proguard-rules.pro")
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
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        resources {
            // License/metadata files that multiple transitive jars ship in
            // identical paths (:core:wallet's web3j-crypto tree: jackson
            // core/databind/annotations + tuweni-bytes/units each ship
            // LICENSE/NOTICE; tuweni also DISCLAIMER; jackson-core ships the
            // FastDoubleParser-* variants). None is read at runtime; the
            // patterns cover the whole family (verified by listing every
            // jar's META-INF — see the worklog, Task 5-ci-fix).
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/DEPENDENCIES"
            excludes += "/META-INF/DISCLAIMER"
            excludes += "/META-INF/LICENSE*"
            excludes += "/META-INF/*LICENSE*"
            excludes += "/META-INF/NOTICE*"
        }
    }
    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core:domain"))
    // Multi-chain wallet core (chain adapters + crypto). App-side wallet
    // layers (contract/engine/bridge/repository/UI) build on it.
    implementation(project(":core:wallet"))
    // `implementation`, deliberately: this is what keeps android.webkit out of
    // this module's compile classpath, so `:app` cannot branch on the engine.
    implementation(project(":engine"))
    // The embedded Node runtime. Names no engine type either, so it is shared
    // with the sibling edition byte for byte.
    implementation(project(":node"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    // Explicit for the ViewTree owner functions the engine host hands down to
    // the WebView's container (setViewTreeLifecycleOwner &c): runtime-compose
    // and viewmodel-compose carry these artifacts only transitively, and an
    // `implementation`-scoped transitive does not reach the compile classpath
    // — the fully-qualified calls were Unresolved in CI until these lines.
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.savedstate)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.foundation)
    debugImplementation(libs.compose.ui.tooling.preview)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.webkit)
    // Pull-to-refresh around the engine host — the WebView emits no Compose
    // nested-scroll signals, so the gesture needs the View-world container.
    implementation(libs.androidx.swiperefreshlayout)

    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    implementation(libs.okhttp)
    implementation(libs.okhttp.doh)
    implementation(libs.zxing.core)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // JVM tests of the data layer fake Room DAOs with mockk (no device needed).
    testImplementation(libs.mockk)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.espresso)
    androidTestImplementation(libs.androidx.uiautomator)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.okhttp.mockwebserver)
    // The runtime's classes are `implementation` in the app, so the instrumented
    // suite names them through this rather than by accident.
    androidTestImplementation(project(":node"))
}
