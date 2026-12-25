import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Bump for every release. CI can override it for test-only builds (-PzoomifyTestVersionCode=N); those are never published.
val zoomifyVersionCode = 21

android {
    namespace = "com.zoomify.camera"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zoomify.camera"
        minSdk = 30          // Android 11: CONTROL_ZOOM_RATIO, i.e. seamless 0.5x <-> 1x on multi-lens phones
        targetSdk = 36
        versionCode = (project.findProperty("zoomifyTestVersionCode") as String?)?.toInt() ?: zoomifyVersionCode
        versionName = "1.2-beta.19"
        manifestPlaceholders["appLabel"] = "MegaCam"
        // Experimental features, on only in the private "lab" build (MegaCam Lab, installed with adb, never on Play).
        buildConfigField("boolean", "SMOOTH_LENS_HOP", "false")
        buildConfigField("boolean", "LAB", "false")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Unsigned on purpose: CI signs releases with the private key from repository secrets
            // (.github/workflows/android.yml). No signing key or password is stored in this repository.
        }
        // Debug builds use Android's standard local debug key (~/.android/debug.keystore), never committed.
        // MegaCam Lab: a private test build that installs next to the Play version (its own package) so new ideas
        // can be tried on a real phone before they reach testers. Debug-signed, never uploaded to Google Play.
        create("lab") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".lab"
            versionNameSuffix = "-lab"
            manifestPlaceholders["appLabel"] = "MegaCam Lab"
            buildConfigField("boolean", "SMOOTH_LENS_HOP", "true")
            buildConfigField("boolean", "LAB", "true")
            matchingFallbacks += listOf("debug")
            // R8 (code shrinking and obfuscation), required by Google Play from February 2027. Tried in Lab first.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
        // CI runs lint on MegaCam Lab (Android 7+) to list calls that need a newer Android than the phone has.
        checkOnly += setOf("NewApi", "InlinedApi")
        textReport = true
        textOutput = file("build/reports/lint-api.txt")
    }
}

// MegaCam Lab also runs on older phones (Android 7 Nougat, e.g. Redmi Note 4) to try features there; the Play build
// stays on Android 11+. Code that needs a newer Android checks the version and falls back.
androidComponents {
    beforeVariants(selector().withBuildType("lab")) { variant ->
        variant.minSdk = 24
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val camerax = "1.5.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    // Not used directly: pins the fragment library some dependencies pull in at 1.1.0, which Play flags as outdated.
    implementation("androidx.fragment:fragment:1.8.5")
    // MegaCam Lab only: on-device person segmentation for Portrait (the model ships inside the Lab APK; the Play
    // build doesn't include it).
    "labImplementation"("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    // ...and any main subject (pets, objects); this model is fetched by Google Play services on first use.
    "labImplementation"("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    // Lab, AI Zoom Enhance: runs the downloaded super-resolution models on the phone (CPU, no Play services needed)
    // and recognises what's in the photo (bundled on-device model) to check the result still shows the same thing.
    "labImplementation"("org.tensorflow:tensorflow-lite:2.17.0")
    "labImplementation"("com.google.mlkit:image-labeling:17.0.9")

    testImplementation("junit:junit:4.13.2")
}
