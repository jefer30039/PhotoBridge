import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// La misma versión que la app del iPhone. 0.9.0 → 900.
val version = Properties().apply { rootDir.resolve("../version.xcconfig").inputStream().use(::load) }
    .getProperty("MARKETING_VERSION")

android {
    namespace = "io.github.jefer30039.photobridge"
    compileSdk = 37
    defaultConfig {
        applicationId = "io.github.jefer30039.photobridge"
        minSdk = 29
        targetSdk = 36
        versionCode = version.split('.').fold(0) { code, part -> code * 100 + part.toInt() }
        versionName = version
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1,INDEX.LIST,io.netty.versions.properties}" }
}

dependencies {
    implementation(project(":storage"))
    implementation(libs.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.backdrop)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.service)
    implementation(libs.splashscreen)
}
