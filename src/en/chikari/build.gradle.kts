import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Chikari"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://chikari.moe"
        lang = "en"
    }

    deeplink {
        path("/novels/..*")
    }
}
