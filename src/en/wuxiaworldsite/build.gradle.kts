import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "WuxiaWorld.Site"
    versionCode = 15
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://wuxiaworld.site"
    }

    deeplink {
        path("/novel/..*")
    }
}
