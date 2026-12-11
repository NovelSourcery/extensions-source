import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Shanghai Fantasy"
    versionCode = 11
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://shanghaifantasy.com"
    }

    deeplink {
        host("shanghaifantasy.com")
        path("/novel/..*")
    }
}
