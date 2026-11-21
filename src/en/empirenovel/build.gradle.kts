import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Empire Novel"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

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
