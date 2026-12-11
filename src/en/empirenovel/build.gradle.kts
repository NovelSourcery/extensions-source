import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Empire Novel"
    versionCode = 2
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://www.empirenovel.com"
    }

    deeplink {
        host("www.empirenovel.com")
        host("empirenovel.com")
        path("/novel/..*")
    }
}
