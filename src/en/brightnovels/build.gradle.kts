import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Bright Novels"
    versionCode = 12
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://brightnovels.com"
    }

    deeplink {
        host("brightnovels.com")
        path("/series/..*")
    }
}
