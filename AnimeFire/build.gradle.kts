version = 1

plugins {
    kotlin("android")
    id("com.android.library")
}

android {
    namespace = "com.AnimeFire"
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
    description = "Site brasileiro de animes em português"
    language = "pt-br"
    authors = listOf("user")
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie")
    iconUrl = "https://animefire.one"
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}
