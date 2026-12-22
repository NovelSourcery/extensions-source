import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Valir Scans"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    theme = "vinenovel"

    source {
        lang = "en"
        baseUrl = "https://valirscans.org"
    }
}
