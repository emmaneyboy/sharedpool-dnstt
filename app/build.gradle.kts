plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing is supplied by CI or a local environment. The release
// workflow materialises the keystore from secrets and exports the
// ANDROID_KEYSTORE_FILE / ANDROID_STORE_PASSWORD / ANDROID_KEY_ALIAS /
// ANDROID_KEY_PASSWORD variables used by the previous Android project;
// RELEASE_KEYSTORE / RELEASE_KEYSTORE_PASSWORD / RELEASE_KEY_ALIAS /
// RELEASE_KEY_PASSWORD are accepted as local aliases. When no keystore is
// configured the release variant falls back to the debug keystore so that
// `assembleRelease` still produces an installable (non-production) APK.
val releaseKeystorePath: String? =
    (System.getenv("ANDROID_KEYSTORE_FILE") ?: System.getenv("RELEASE_KEYSTORE"))?.takeIf { it.isNotBlank() }
val releaseStorePassword: String? =
    System.getenv("ANDROID_STORE_PASSWORD") ?: System.getenv("RELEASE_KEYSTORE_PASSWORD")
val releaseKeyAlias: String? =
    System.getenv("ANDROID_KEY_ALIAS") ?: System.getenv("RELEASE_KEY_ALIAS")
val releaseKeyPassword: String? =
    System.getenv("ANDROID_KEY_PASSWORD") ?: System.getenv("RELEASE_KEY_PASSWORD")
val hasReleaseSigning = releaseKeystorePath != null

// Version overrides for CI releases: -PversionName=1.2.3 -PversionCode=42.
val appVersionName: String =
    (findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "1.0.0"
val appVersionCode: Int =
    (findProperty("versionCode") as String?)?.toIntOrNull()?.takeIf { it > 0 } ?: 1

android {
    namespace = "com.sharedpool.dnstt"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.sharedpool.dnstt"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
                cFlags += listOf("-O2", "-Wall", "-Wextra")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        getByName("debug") {
            isMinifyEnabled = false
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
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/INDEX.LIST",
            )
        }
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // Go core produced by `scripts/build-go-core.sh` (gomobile bind).
    implementation(files("libs/go-core.aar"))

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.navigation:navigation-compose:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM tests; Android's stub throws.
    testImplementation("org.json:json:20240303")
}
