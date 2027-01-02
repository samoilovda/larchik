plugins { id("com.android.application") }

// The addon "Safe": a program for Larchik to run, and nothing else. It has no code of its own, no windows and no permissions.
android {
    namespace = "icu.samoilov.archiver.safe"
    compileSdk = 37
    defaultConfig {
        applicationId = "icu.samoilov.archiver.safe"
        minSdk = 30
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    androidResources { localeFilters += listOf("en", "ru", "es") }
    packaging { resources { excludes += listOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") } }
    // Android only lets programs run that it unpacked itself.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += "**/libsafe.so" } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("debug") } }
}

tasks.named("preBuild") {
    val engine = file("src/main/jniLibs/arm64-v8a/libsafe.so")
    doFirst { check(engine.exists()) { "libsafe.so is missing: run native/build-safe.sh" } }
}
