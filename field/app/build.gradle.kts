// skein-ot8k — Skein Field: a second app built from Skein's own sources.
//
// It compiles everything under `app/src/main` (shell, vault, chat, editor)
// plus its own code under `field/app/src/main`, and installs beside Skein
// under a different application id, so it has its own storage, its own
// Keystore keys and therefore its own vault. Nothing here is shared with
// Skein at runtime.
//
// This is the ONLY module allowed to request the INTERNET permission
// (`ManifestGuardTask.FIELD_APP_PATH`), and `:app` is forbidden from
// depending on anything under `:field` (`DependencyGuardTask`).
//
// The dependency list mirrors `app/build.gradle.kts`; keep the two in step.

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("app.skein.guard.manifest")
    id("app.skein.guard.dependency")
    // Keeps network APIs out of Field's app and card code; `:field:net` is the only place for them.
    id("app.skein.guard.network")
}

val skeinMain = rootProject.file("app/src/main")

android {
    // Same namespace as Skein so the shared sources' `app.skein.R` and
    // `app.skein.BuildConfig` resolve; the installed identity is the
    // applicationId below.
    namespace = "app.skein"
    compileSdk = 37

    sourceSets.getByName("main") {
        manifest.srcFile(skeinMain.resolve("AndroidManifest.xml"))
        kotlin.directories.add(skeinMain.resolve("kotlin").path)
        res.directories.add(skeinMain.resolve("res").path)
    }
    // Field's manifest additions outrank the shared main manifest only from a
    // build-type source set, so both build types point at the one overlay.
    sourceSets.getByName("debug") { manifest.srcFile("src/overlay/AndroidManifest.xml") }
    sourceSets.getByName("release") { manifest.srcFile("src/overlay/AndroidManifest.xml") }

    defaultConfig {
        applicationId = "app.skein.field"
        minSdk = 30
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0-field"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("foss") {
            dimension = "distribution"
            buildConfigField("boolean", "FOSS", "true")
            ndk {
                abiFilters += "arm64-v8a"
            }
        }
        create("dev") {
            dimension = "distribution"
            buildConfigField("boolean", "FOSS", "false")
            ndk {
                abiFilters += "arm64-v8a"
                abiFilters += "x86_64"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                rootProject.file("app/proguard-rules.pro"),
            )
            vcsInfo {
                include = false
            }
        }
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

dependencies {
    // Field only.
    implementation(project(":field:extrawork"))
    implementation(project(":field:net"))

    // Mirrors app/build.gradle.kts.
    implementation(project(":core:model"))
    implementation(project(":core:vault"))
    implementation(project(":inference-service"))
    implementation(project(":embedder-service"))
    implementation(project(":feature:shell"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:editor"))
    implementation(project(":feature:timeline"))
    implementation(project(":feature:graph"))
    implementation(project(":feature:chat"))
    implementation(project(":feature:models"))
    implementation(project(":core:rag"))
    implementation(project(":core:inference"))
    implementation(project(":core:export"))
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.coroutines.core)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.material3)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(":testing-fakes"))
}
