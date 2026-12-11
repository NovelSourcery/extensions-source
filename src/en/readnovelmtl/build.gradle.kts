import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "ReadNovelMtl"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://readnovelmtl.com"
    }

    deeplink {
        host("readnovelmtl.com")
        path("/novel/..*")
    }
}
