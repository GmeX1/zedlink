plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val hasGoogleServicesJson =
    file("google-services.json").exists() || file("src/fcm/google-services.json").exists()
if (hasGoogleServicesJson) {
    apply(plugin = "com.google.gms.google-services")
}

tasks.configureEach {
    if (name.contains("Foss", ignoreCase = true) && name.contains("GoogleServices", ignoreCase = true)) {
        enabled = false
    }
}

android {
    namespace = "dev.zedlink.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.zedlink.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 36
        versionName = "0.4.4"
        buildConfigField("String", "UI_REVISION", "\"2026.12.18.8\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    flavorDimensions += "push"
    productFlavors {
        create("fcm") {
            dimension = "push"
            versionNameSuffix = "-fcm"
            buildConfigField("boolean", "FCM_FLAVOR", "true")
        }
        create("foss") {
            dimension = "push"
            versionNameSuffix = "-foss"
            buildConfigField("boolean", "FCM_FLAVOR", "false")
        }
    }
    val releaseStorePath = System.getenv("ZEDLINK_RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }
    val releaseStorePassword = System.getenv("ZEDLINK_RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = System.getenv("ZEDLINK_RELEASE_KEY_ALIAS") ?: "zedlink"
    val releaseKeyPassword = System.getenv("ZEDLINK_RELEASE_KEY_PASSWORD") ?: releaseStorePassword
    signingConfigs {
        if (releaseStorePath != null && !releaseStorePassword.isNullOrEmpty() && !releaseKeyPassword.isNullOrEmpty()) {
            create("release") {
                storeFile = file(releaseStorePath)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.0")
    // Keep the camera capture activity on a current AndroidX Fragment runtime.
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    "fcmImplementation"(platform("com.google.firebase:firebase-bom:33.9.0"))
    "fcmImplementation"("com.google.firebase:firebase-messaging-ktx")
    "fcmImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
