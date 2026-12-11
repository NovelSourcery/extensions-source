import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Wuxia World"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.wuxiaworld.com"
    }

    deeplink {
        host("www.wuxiaworld.com")
        host("wuxiaworld.com")
        path("/novel/..*")
    }
}
