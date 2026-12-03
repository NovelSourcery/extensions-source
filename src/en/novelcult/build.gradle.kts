import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelCult"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        lang = "en"
        baseUrl = "https://novelcult.com"
    }

    deeplink {
        host("novelcult.com")
        host("www.novelcult.com")
        path("/novels/..*")
    }
}
