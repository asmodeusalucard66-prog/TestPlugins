import com.lagradost.cloudstream3.gradle.CloudstreamExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.lagradost.cloudstream3.gradle")
}

val localToken: String =
    providers.gradleProperty("TOMATO_TOKEN")
        .orElse(providers.environmentVariable("TOMATO_TOKEN"))
        .orElse("")
        .get()

android {
    namespace = "com.tomato.local"

    defaultConfig {
        buildConfigField(
            "String",
            "TOMATO_DEFAULT_TOKEN",
            "\"${localToken.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        )
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8)
    }
}

cloudstream {
    language = "pt-br"
    description = "Tomato Animes provider (auth via token)"
    authors = listOf("user")
    status = 1 // 1 = OK
    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    iconUrl = "https://prod-api.tomatoanimes.com/favicon.ico"
}

dependencies {
    val cloudstream by configurations
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.16.1")
    cloudstream("com.lagradost.cloudstream3:cloudstream:pre-release")
}
}
