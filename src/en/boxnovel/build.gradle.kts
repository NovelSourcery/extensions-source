import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelNice"
    versionCode = 16
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://novelnice.com"
        id = 7944537582591806060L
    }

    deeplink {
        host("novelnice.com")
        path("/read/..*")
        path("/novel/..*")
    }
}
