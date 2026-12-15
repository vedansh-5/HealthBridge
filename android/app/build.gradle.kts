plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val sharePackage = providers.gradleProperty("healthbridge.sharePackage").orElse("").get()
require(sharePackage.isEmpty() || sharePackage.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")))

android {
    namespace = "dev.vedansh.healthbridge"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.vedansh.healthbridge"
        minSdk = 34
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SHARE_PACKAGE", "\"$sharePackage\"")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.work:work-runtime-ktx:2.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
