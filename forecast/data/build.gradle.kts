plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.sl.meteoone.forecast.data"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "com.sl.meteoone.forecast.data.execution.GhcnhProbeInstrumentation"
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            keepDebugSymbols += "**/*.so"
        }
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

    implementation(project(":forecast:domain"))
    implementation(project(":forecast:openmeteo"))
    implementation(project(":forecast:official"))
    implementation(project(":forecast:verification-weighting"))
    api(project(":verification:domain"))
    implementation(project(":core:network"))

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.junit)
    testImplementation(libs.commons.compress)
}
