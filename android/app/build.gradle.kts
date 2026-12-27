plugins { id("com.android.application") }
android {
    namespace = "dev.fieldlab.probe"
    compileSdk = 37
    ndkVersion = "28.2.13676358"
    defaultConfig {
        applicationId = "dev.fieldlab.probe"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1-probe"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    buildTypes { getByName("release") { isMinifyEnabled = false } }
}
