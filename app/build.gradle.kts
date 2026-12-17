import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
val emulatorApiUrl = "http://10.0.2.2:8000"
val deployedApiUrl = "https://aula-clara-api.onrender.com"
val downloadSite = "https://aula-clara-descargas.onrender.com"
val testUpdateFeed = providers.gradleProperty("AULA_CLARA_TEST_UPDATES").orNull == "true"
val apiUrl = (providers.gradleProperty("AULA_CLARA_API_URL").orNull
    ?: localProperties.getProperty("AULA_CLARA_API_URL") ?: deployedApiUrl).trimEnd('/')
if (apiUrl != emulatorApiUrl) {
    val uri = URI(apiUrl)
    require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
        uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null) {
        "AULA_CLARA_API_URL debe ser el origen HTTPS del backend"
    }
}

android {
    namespace = "ec.edu.aulaclara"
    compileSdk = 36
    defaultConfig {
        applicationId = "ec.edu.aulaclara"
        minSdk = 26
        targetSdk = 35
        versionCode = 18
        versionName = "0.7.10"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val releaseApiUrl = if (apiUrl == emulatorApiUrl) deployedApiUrl else apiUrl
        buildConfigField("String", "AULA_CLARA_API_URL", "\"$releaseApiUrl\"")
        buildConfigField("String", "AULA_CLARA_DOWNLOAD_SITE", "\"$downloadSite\"")
        buildConfigField("String", "AULA_CLARA_UPDATE_MANIFEST", "\"$downloadSite/latest-android.json\"")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    buildTypes {
        debug {
            buildConfigField("String", "AULA_CLARA_API_URL", "\"$apiUrl\"")
            if (testUpdateFeed) {
                buildConfigField("String", "AULA_CLARA_UPDATE_MANIFEST", "\"$emulatorApiUrl/latest-android.json\"")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets {
        getByName("test").java.srcDir("src/testing/java")
        getByName("androidTest").java.srcDir("src/testing/java")
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            test.maxHeapSize = "1g"
            test.testLogging {
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                showStandardStreams = true
            }
            test.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "javax.net.ssl.trustStore").forEach { name ->
                System.getProperty(name)?.let { test.systemProperty(name, it) }
            }
        }
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("androidx.room:room-runtime:2.7.1")
    implementation("androidx.room:room-ktx:2.7.1")
    kapt("androidx.room:room-compiler:2.7.1")
    val composeBom = platform("androidx.compose:compose-bom:2025.04.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.navigation:navigation-compose:2.8.9")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

kapt { arguments { arg("room.schemaLocation", "$projectDir/schemas") } }

