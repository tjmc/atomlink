plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.atomlink.aoabridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.atomlink.aoabridge"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")

    implementation("com.divpundir.mavlink:definitions:1.2.15")
    implementation("com.divpundir.mavlink:connection-udp:1.2.15")
    implementation("com.divpundir.mavlink:adapter-coroutines:1.2.15")

    testImplementation("junit:junit:4.13.2")
}
