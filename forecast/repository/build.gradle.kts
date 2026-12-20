plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.sl.meteoone.forecast.repository"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "com.sl.meteoone.forecast.repository.ProspectiveCampaignCaptureInstrumentation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs { keepDebugSymbols += "**/*.so" }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }

    lint {
        abortOnError = true
    }
}

dependencies {
    api(project(":core:model"))
    api(libs.kotlinx.coroutines.core)

    implementation(project(":core:database"))
    implementation(project(":forecast:data"))
    implementation(project(":forecast:verification-weighting"))
    implementation(project(":verification:domain"))
    implementation(project(":verification:data"))

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
}
