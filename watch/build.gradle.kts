import com.android.build.api.variant.BuildConfigField

buildscript {
    dependencies {
        // HrGate, from the included build-logic build.
        classpath("io.github.barkerd427.wgerwear:build-logic")
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val explicitBaseUrl = findProperty("wger.baseUrl") as String?
// The 10.0.2.2 default applies to debug only; release requires an explicit -Pwger.baseUrl (checked lazily below).
val wgerBaseUrl = explicitBaseUrl ?: "http://10.0.2.2:8000"
val wgerClientId = (findProperty("wger.clientId") as String?) ?: "wger-wear"
val deviceSourceConfirmed = (findProperty("wger.deviceSourceConfirmed") as String?)?.toBoolean() ?: false

// W-15: release signing from Gradle properties (-Pwger.signing.*) or their WGER_SIGNING_* environment
// variables (the signing secrets are read from the environment); never from a committed file. Missing values fail release packaging only.
fun signingValue(name: String): String? =
    (findProperty(name) as String?) ?: providers.environmentVariable(HrGate.SIGNING_KEYS.getValue(name)).orNull
val releaseSigning = runCatching { HrGate.releaseSigning(::signingValue) }

// W-14: the e2e tokens are read only when instrumented tests run (never stored in a configuration-cache
// entry: those tasks are marked incompatible below).
val runsInstrumentedTests = gradle.startParameter.taskNames.any { "AndroidTest" in it }

android {
    namespace = "io.github.barkerd427.wgerwear"
    compileSdk { version = release(37) } // powersync 1.15.x AAR metadata needs minCompileSdk 37

    defaultConfig {
        applicationId = "io.github.barkerd427.wgerwear"
        minSdk = 30
        targetSdk = 36
        versionCode = 7
        versionName = "0.2.3"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // scripts/emulator-tests.sh only: the local dev stack's test-user token for SyntheticHrTest, from
        // the environment so it never appears on a command line. Unset everywhere else (the test skips).
        // The e2e suite (WatchE2eTest, Task 13), driven by family-assistant scripts/watch-e2e/run.sh.
        // W-14: read only for an instrumented-test invocation.
        if (runsInstrumentedTests) {
            mapOf(
                "WGER_TEST_ACCESS_TOKEN" to "testAccessToken",
                "WGER_TEST_REFRESH_TOKEN" to "testRefreshToken",
                "WGER_E2E_TEST_USER" to "testUser",
                "WGER_E2E_DEVICE_GRANT" to "deviceGrant",
                "WGER_E2E_BASE_URL" to "wgerBaseUrl",
            ).forEach { (env, arg) ->
                providers.environmentVariable(env).orNull?.let { testInstrumentationRunnerArguments[arg] = it }
            }
        }
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    buildFeatures {
        buildConfig = true
        compose = true
    }
    signingConfigs {
        releaseSigning.getOrNull()?.let { v ->
            create("release") {
                storeFile = file(v.storeFile)
                storePassword = v.storePassword
                keyAlias = v.keyAlias
                keyPassword = v.keyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // W-16: R8 rules for what reflection, JNI and serialization reach (watch/proguard-rules.pro).
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // W-16: the release build (same R8 and resource shrinking, same signing) pointed at the local
        // dev stack, for the minified smoke and e2e on the emulator. Never distributed.
        create("releaseLocal") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// W-15: packaging a signed build type without its signing values fails here, naming what to set.
val signingProblem: String? = releaseSigning.exceptionOrNull()?.message
val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    doLast { signingProblem?.let { throw GradleException(it) } }
}
tasks.configureEach {
    if (name == "preReleaseBuild" || name == "preReleaseLocalBuild") dependsOn(checkReleaseSigning)
    // W-14: tasks that carry the e2e tokens never go into a configuration-cache entry.
    if (name.startsWith("connected") && name.endsWith("AndroidTest")) {
        notCompatibleWithConfigurationCache("instrumented tests carry local e2e tokens from the environment")
    }
}

fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

androidComponents {
    onVariants { variant ->
        // Configuration-time gate for every variant: throws (fails the build) for a non-local
        // wger.baseUrl unless -Pwger.deviceSourceConfirmed=true.
        val hrAllowed = HrGate.hrSinkAllowed(wgerBaseUrl, deviceSourceConfirmed)
        if (variant.buildType == "release") {
            // Lazy: only evaluated when the release BuildConfig is generated, so debug and test tasks still run.
            // W-11: an explicit https:// URL.
            variant.buildConfigFields?.put(
                "WGER_BASE_URL",
                providers.provider {
                    val url = try {
                        HrGate.releaseBaseUrl(explicitBaseUrl)
                    } catch (e: IllegalStateException) {
                        throw GradleException(e.message!!)
                    }
                    BuildConfigField("String", quoted(url), null)
                },
            )
        } else if (variant.buildType == "releaseLocal") {
            variant.buildConfigFields?.put(
                "WGER_BASE_URL",
                providers.provider {
                    if (!HrGate.isLocal(wgerBaseUrl)) throw GradleException("releaseLocal is for the local dev stack only, got $wgerBaseUrl")
                    BuildConfigField("String", quoted(wgerBaseUrl), null)
                },
            )
        } else {
            variant.buildConfigFields?.put("WGER_BASE_URL", BuildConfigField("String", quoted(wgerBaseUrl), null))
        }
        variant.buildConfigFields?.put("WGER_CLIENT_ID", BuildConfigField("String", quoted(wgerClientId), null))
        variant.buildConfigFields?.put("HR_SINK_ALLOWED", BuildConfigField("boolean", hrAllowed.toString(), null))
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.ktor.client.okhttp)
    implementation(libs.health.services)
    implementation(libs.wear.phone.interactions)
    implementation(libs.coroutines.guava)
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.foundation)
    implementation(libs.activity.compose)
    implementation(libs.work.runtime)
    implementation(libs.tink.android)
    implementation(libs.datastore)
    implementation(libs.wear.ongoing)
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.wear.tiles.testing)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.ktor.client.mock)
    // The platform tile renderer for the on-device TileSmokeTest. tiles-testing (TestTileClient) is built
    // on Robolectric's ServiceController, so it runs in the JVM tests only: on the device Robolectric
    // replaces androidx.test's main-thread checker and breaks every instrumented test.
    androidTestImplementation(libs.wear.tiles.renderer)
    debugImplementation(libs.compose.ui.test.manifest)
}
