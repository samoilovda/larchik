plugins { id("com.android.application") }

// The addon "Bridge": the part that speaks with the network, and nothing else. Its windows are in Larchik, see docs/link.md.
android {
    namespace = "icu.samoilov.archiver.bridge"
    compileSdk = 37
    defaultConfig {
        applicationId = "icu.samoilov.archiver.bridge"
        minSdk = 30
        // With 37 Android asks for a permission of its own to reach the local network: raise it together with the code for that.
        targetSdk = 36
        versionCode = 2
        versionName = "0.3.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    androidResources { localeFilters += listOf("en", "ru", "es") }
    packaging { resources { excludes += listOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") } }
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/liblink.so" } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("debug") } }
}

tasks.named("preBuild") {
    val engine = file("src/main/jniLibs/arm64-v8a/liblink.so")
    doFirst { check(engine.exists()) { "liblink.so is missing: run native/build-link.sh" } }
}
