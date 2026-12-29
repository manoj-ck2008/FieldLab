import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.fieldlab.probe"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.fieldlab.probe"
        minSdk = 31
        targetSdk = 37
        versionCode = 3
        versionName = "0.3.0-local-rc"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    flavorDimensions += "capabilities"
    productFlavors {
        create("core") {
            dimension = "capabilities"
            buildConfigField("boolean", "CAMERA_CAPTURE_ENABLED", "false")
        }
        create("optics") {
            dimension = "capabilities"
            applicationIdSuffix = ".optics"
            versionNameSuffix = "-optics"
            buildConfigField("boolean", "CAMERA_CAPTURE_ENABLED", "true")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    signingConfigs {
        // Explicit local test keystore only (never a production release key).
        // Credentials loaded from gitignored local.signing.properties or environment variables.
        val localKey = file("${rootDir}/local-test.jks")
        val signingPropsFile = file("${rootDir}/local.signing.properties")
        val props = Properties()
        if (signingPropsFile.exists()) {
            signingPropsFile.inputStream().use { props.load(it) }
        }
        val ksPass = System.getenv("FIELDLAB_LOCAL_KS_PASS") ?: props.getProperty("storePassword")
        val keyPass = System.getenv("FIELDLAB_LOCAL_KEY_PASS") ?: props.getProperty("keyPassword")
        val alias = System.getenv("FIELDLAB_LOCAL_KEY_ALIAS") ?: props.getProperty("keyAlias")
        if (localKey.exists() && !ksPass.isNullOrBlank() && !keyPass.isNullOrBlank() && !alias.isNullOrBlank()) {
            create("localTest") {
                storeFile = localKey
                storePassword = ksPass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfigs.findByName("localTest")?.let { signingConfig = it }
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = false
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.03.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
