plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.davidtorresrial.pacmanbot"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.davidtorresrial.pacmanbot"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    testOptions {
        unitTests.all {
            // Forwarded so `./gradlew testDebugUnitTest -Pdocs` can regenerate README images.
            it.systemProperty("docs.out", rootProject.file("docs").absolutePath)
            if (project.hasProperty("docs")) it.systemProperty("docs.render", "true")
        }
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
}