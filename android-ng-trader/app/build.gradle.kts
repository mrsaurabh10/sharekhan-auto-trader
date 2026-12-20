plugins {
    id("com.android.application")
}

android {
    namespace = "org.com.sharekhan.ng"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.com.sharekhan.ng"
        minSdk = 26
        targetSdk = 34
        versionCode = 11
        versionName = "0.3.0"
        buildConfigField("String", "SERVER_URL", "\"https://esophagus-steam-iodize.ngrok-free.dev\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            providers.gradleProperty("appNgDebugServerUrl").orNull?.let { url ->
                applicationIdSuffix = ".preview"
                require(url.matches(Regex("http://10\\.0\\.2\\.2:[0-9]+"))) {
                    "The debug override must use the Android emulator loopback address."
                }
                buildConfigField("String", "SERVER_URL", "\"$url\"")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
