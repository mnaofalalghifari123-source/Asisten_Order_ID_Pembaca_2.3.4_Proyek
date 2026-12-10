plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.assistant.lalamoveauto"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.assistant.lalamoveauto.pembaca"
        minSdk = 26
        targetSdk = 34
        versionCode = 11
        versionName = "2.3.4"
    }
    signingConfigs.getByName("debug") {
        enableV1Signing = true
        enableV2Signing = true
    }
    buildTypes.getByName("debug") {
        signingConfig = signingConfigs.getByName("debug")
    }
    buildFeatures {
        viewBinding = true
        aidl = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

val mockitoAgent by configurations.creating
val mockito = "org.mockito:mockito-core:5.14.2"

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation(mockito)
    mockitoAgent(mockito) { isTransitive = false }
}

tasks.withType<Test>().configureEach {
    doFirst { jvmArgs("-javaagent:${mockitoAgent.singleFile.absolutePath}") }
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
    }
}
