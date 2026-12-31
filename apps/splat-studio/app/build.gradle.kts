plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Brush's Rust core is built separately with cargo-ndk into this folder (see README.md).
val brushJniLibs = System.getenv("BRUSH_JNILIBS") ?: "src/main/jniLibs"

android {
    namespace = "io.b8z.splatstudio"
    compileSdk = 35
    // Same NDK as upstream Brush (apps/brush-app/app/build.gradle).
    ndkVersion = "25.2.9519653"

    defaultConfig {
        applicationId = "io.b8z.splatstudio"
        // Brush's Android app needs API 33 (Vulkan via wgpu, GameActivity).
        minSdk = 33
        targetSdk = 35
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "0.1.0"
        // Phones are arm64; CI also builds x86_64 to start the app in an emulator.
        ndk { abiFilters += System.getenv("STUDIO_ABI") ?: "arm64-v8a" }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_static") } }
    }

    // Corrects a scan's camera positions before training (Align.kt).
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }

    sourceSets {
        getByName("main") {
            // Reuse Brush's own Java glue (GameActivity host + file picker) unchanged, so
            // pulling upstream Brush stays a plain merge.
            java.srcDirs("src/main/java", "../../brush-app/app/src/main/java")
            jniLibs.srcDirs(brushJniLibs)
        }
    }

    signingConfigs {
        // Release signing from environment (CI secrets); falls back to debug signing so builds always install.
        create("release") {
            val ks = System.getenv("SIGNING_KEYSTORE")
            if (!ks.isNullOrEmpty() && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    packaging {
        jniLibs {
            // Compress the 130 MB Rust library in the APK (about a third of the download);
            // Android extracts it at install.
            useLegacyPackaging = true
            // cargo-ndk also copies dependency cdylibs (turso); libbrush_app.so doesn't load them.
            excludes += "**/libturso*.so"
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("com.google.ar:core:1.58.0")
    implementation("androidx.core:core:1.13.1")
    // Brush's activity: GameActivity must match the android-activity release in Cargo.lock
    // (0.6.1 is built against 4.4.0). With another version Brush quits as it starts.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.games:games-activity:4.4.0")
    testImplementation("junit:junit:4.13.2")
}
