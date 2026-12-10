import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelLib"
    versionCode = 6
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.novellib.online"
    }

    deeplink {
        host("www.novellib.online")
        path("/novel/..*")
    }
}
