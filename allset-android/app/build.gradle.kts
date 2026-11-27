import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val localApiProperties = Properties()
val localApiFile = rootProject.file("local.properties")
if (localApiFile.exists()) {
    localApiFile.inputStream().use { inputStream -> localApiProperties.load(inputStream) }
}

android {
    namespace = "com.allset.mobile"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.allset.mobile"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        val configuredApi = providers.gradleProperty("allsetApiBaseUrl")
            .orElse(localApiProperties.getProperty("allsetApiBaseUrl") ?: "http://10.0.2.2:8787").get()
        buildConfigField("String", "API_BASE_URL", "\"${configuredApi.replace("\"", "\\\"")}\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("org.purejava:tweetnacl-java:1.1.4")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
