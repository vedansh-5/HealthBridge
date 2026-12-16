plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val sharePackage = providers.gradleProperty("healthbridge.sharePackage").orElse("").get()
require(sharePackage.isEmpty() || sharePackage.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")))
val localInstall = providers.gradleProperty("healthbridge.localInstall").orNull == "true"

android {
    namespace = "dev.vedansh.healthbridge"
    compileSdk = 36
    compileSdkExtension = 19

    defaultConfig {
        applicationId = "dev.vedansh.healthbridge"
        minSdk = 34
        targetSdk = 36
        versionCode = 9
        versionName = "0.9.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SHARE_PACKAGE", "\"$sharePackage\"")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (localInstall) signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging.resources.excludes += setOf(
        "org/fusesource/jansi/internal/native/**", "META-INF/native-image/jansi/**",
        "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
    )
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.1")
    implementation("androidx.work:work-runtime-ktx:2.10.2")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.github.mwiede:jsch:2.28.9")
    implementation("io.modelcontextprotocol:kotlin-sdk-server:0.10.0")
    implementation("io.ktor:ktor-server-cio:3.2.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.2.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.2.3")
    implementation("org.slf4j:slf4j-nop:2.0.17")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // The testing artifact pins a prerelease client. Use the app's stable client in tests.
    androidTestImplementation("androidx.health.connect:connect-testing:1.0.0-alpha03") { isTransitive = false }
}
