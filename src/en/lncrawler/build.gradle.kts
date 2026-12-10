import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LnCrawler"
    versionCode = 11
    contentWarning = ContentWarning.SAFE

    source {
        lang = "all"
        baseUrl = "https://lncrawler.monster"
    }

    deeplink {
        host("lncrawler.monster")
        path("/novels/..*")
    }
}
