import io.github.keiyoushi.gradle.api.ContentWarning
import io.github.keiyoushi.gradle.tasks.GenerateManifestTask

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Remanga"
    versionCode = 180 + providers.environmentVariable("REMANGA_BUILD_NUMBER").orNull.orEmpty().ifEmpty { "0" }.toInt()
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        name = "Remanga"
        lang = "ru"
        baseUrl = "https://remanga.org"
        // Keeps the ID used by the previously published Tachiyomi/Mihon Remanga extensions,
        // so existing libraries migrate as a regular update.
        id = 8983242087533137528L
    }

    deeplink {
        path("/titles/..*")
        path("/manga/..*")
    }
}

tasks.withType<GenerateManifestTask>().configureEach {
    dataExtractionRules.set("data_extraction_rules")
}

dependencies {
    testImplementation(libs.bundles.common)
    testImplementation(libs.tachiyomi.lib.v16)
    testImplementation(libs.junit)
}

android {
    // The signing job receives only the APK and metadata. Gradle never needs either production key.
    if (providers.gradleProperty("remangaUnsignedApk").orNull == "true") {
        buildTypes.named("release") {
            signingConfig = null
        }
    }

    // The extension plugin compiles everything under src/ into the APK.
    sourceSets.named("test") {
        kotlin.directories.add("test")
    }

    defaultConfig {
        // Use the final version code, including the CI run number in release builds.
        buildConfigField("String", "EXT_VERSION", "\"1.6.\" + ${keiyoushi.versionCode.get()}")
    }
}

// Source codegen requires @Source and applies only to the extension itself.
tasks.matching { it.name == "kspDebugUnitTestKotlin" }.configureEach {
    enabled = false
}
