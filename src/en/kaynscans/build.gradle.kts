import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Kayn Scans"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    theme = "vinenovel"

    source {
        lang = "en"
        baseUrl = "https://kaynscans.com"
    }
}
