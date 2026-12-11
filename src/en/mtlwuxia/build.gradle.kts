import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "MTL Wuxia"
    versionCode = 7
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://mtlwuxia.com"
    }

    deeplink {
        host("mtlwuxia.com")
        path("/novel/..*")
    }
}
