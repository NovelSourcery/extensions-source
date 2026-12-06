import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelNice"
    versionCode = 15
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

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
