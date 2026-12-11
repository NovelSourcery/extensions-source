import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelHi"
    versionCode = 7
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelhi.com"
    }

    deeplink {
        host("novelhi.com")
        path("/s/..*")
    }
}
