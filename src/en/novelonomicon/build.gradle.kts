import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Novelonomicon"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelonomicon.com"
    }

    deeplink {
        host("novelonomicon.com")
        path("/novels/..*")
    }
}
