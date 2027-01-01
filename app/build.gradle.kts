plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "icu.samoilov.archiver"
    compileSdk = 37
    defaultConfig {
        applicationId = "icu.samoilov.archiver"
        minSdk = 30
        targetSdk = 36
        versionCode = 24
        versionName = "0.3.3"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { compose = true }
    // Texts are in three languages, and the libraries bring eighty.
    androidResources { localeFilters += listOf("en", "ru", "es") }
    // Licences are in assets, and nobody reads the rest.
    packaging { resources { excludes += listOf("META-INF/**/LICENSE*", "META-INF/*.version", "META-INF/*.kotlin_module", "kotlin/**", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") } }
    // The cores are programs: Android only lets an app run files it unpacked itself.
    packaging { jniLibs { useLegacyPackaging = true; keepDebugSymbols += listOf("**/lib7zz.so", "**/libcore.so", "**/libdocs.so") } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("debug") } }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.material3:material3")
    // Only the icons in use stay in the APK.
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}

// Without the cores the app would build and then open nothing.
val cores = listOf("libcore.so" to "native/build-core.sh", "lib7zz.so" to "native/build-7zz.sh", "libdocs.so" to "native/build-docs.sh").map { (name, script) -> file("src/main/jniLibs/arm64-v8a/$name") to script }
tasks.named("preBuild") {
    doFirst { cores.forEach { (library, script) -> check(library.exists()) { "${library.name} is missing: run $script" } } }
}

// The tests run the core built for this Mac: a new one means running them again.
tasks.withType<Test>().configureEach { inputs.files(rootProject.files("build/rust/release/archiver-core", "build/rust-safe/release/archiver-core", "build/rust-docs/release/larchik-docs", "build/7zz-mac/7zz", "build/fixtures/rar")).withPropertyName("core") }
