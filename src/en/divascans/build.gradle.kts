import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Diva Scans"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    theme = "vinenovel"

    source {
        lang = "en"
        baseUrl = "https://divascans.org"
    }
}
