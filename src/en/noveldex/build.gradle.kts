import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelDex"
    versionCode = 13
    contentWarning = ContentWarning.NSFW

    source {
        lang = "en"
        baseUrl = "https://noveldex.io"
    }

    deeplink {
        host("noveldex.io")
        path("/series/..*")
    }
}
