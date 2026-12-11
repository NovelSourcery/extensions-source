import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Arab Novels"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        name = "Arab Novels"
        lang = "ar"
        baseUrl = "https://arabnovels.com"
    }

    deeplink {
        path("/novels/.+")
    }
}
