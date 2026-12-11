import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelCult"
    versionCode = 2
    contentWarning = ContentWarning.MIXED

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
