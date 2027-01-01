plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "icu.samoilov.archiver.bridge"
    compileSdk = 37
    defaultConfig {
        applicationId = "icu.samoilov.archiver.bridge"
        minSdk = 30
        // With 37 Android asks for a permission of its own to reach the local network: raise it together with the code for that.
        targetSdk = 36
        versionCode = 1
        versionName = "0.3.0"
    }
    buildFeatures { compose = true }
    // Texts are in three languages, and the libraries bring eighty.
    androidResources { localeFilters += listOf("en", "ru", "es") }
    packaging { resources { excludes += listOf("META-INF/**/LICENSE*", "META-INF/*.version", "META-INF/*.kotlin_module", "kotlin/**", "DebugProbesKt.bin", "kotlin-tooling-metadata.json") } }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true
        proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        signingConfig = signingConfigs.getByName("debug") } }
}

// The same versions as in :app, and nothing it does not have.
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.08.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
