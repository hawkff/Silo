plugins {
    alias(libs.plugins.android.application)
}

android {
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    buildToolsVersion = "37.0.0"
    defaultConfig {
        applicationId = "xyz.serenitty.silo.helper"
        minSdk = 33
        targetSdk = 37
        versionCode = providers.gradleProperty("silo.helperVersion").get().toInt()
        versionName = versionCode.toString()
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint {
        disable += "MissingApplicationIcon"
    }
    namespace = "xyz.serenitty.silo.helper"
}

dependencies {
    testImplementation(libs.junit)
}
