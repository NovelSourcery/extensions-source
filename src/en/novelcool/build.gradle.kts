import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelCool"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelcool.com"
    }

    deeplink {
        host("novelcool.com")
        path("/novel/..*")
    }
}
