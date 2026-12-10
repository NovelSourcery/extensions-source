import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelHall"
    versionCode = 11
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.novelhall.com"
    }

    deeplink {
        host("novelhall.com")
        host("www.novelhall.com")
        path("/..*")
    }
}
