import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LightNovel.to"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://lightnovel.to"
    }

    deeplink {
        host("lightnovel.to")
        path("/novel/..*")
    }
}
