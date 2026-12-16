version = 1

plugins {
    kotlin("android")
    id("com.android.library")
}

android {
    namespace = "com.AnRoll"
    compileSdk = 33

    defaultConfig {
        minSdk = 21
        targetSdk = 33
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

cloudstream {
    description = "AnRoll - Animes online dublados e legendados em HD"
    language = "pt-br"
    authors = listOf("SeuUsuario")
    // 0: Down | 1: Ok | 2: Slow | 3: Beta only
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    iconUrl = "https://anroll.cc/wp-content/uploads/2026/05/favicon-anroll-pwa.png"
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}
