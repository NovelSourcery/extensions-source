import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "FreeGoodNovel"
    versionCode = 2
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://freegoodnovel.com"
    }

    deeplink {
        host("freegoodnovel.com")
        path("/novel/..*")
    }
}
