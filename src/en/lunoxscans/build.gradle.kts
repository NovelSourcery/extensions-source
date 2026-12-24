import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Lunox Scans"
    versionCode = 14
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://lunoxscans.com"
    }

    deeplink {
        path("/series/..*")
    }
}
