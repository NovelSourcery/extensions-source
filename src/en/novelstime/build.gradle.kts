import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelsTime"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        lang = "en"
        baseUrl = "https://www.novelstime.com"
    }

    deeplink {
        host("www.novelstime.com")
        host("novelstime.com")
        path("/novel/..*")
    }
}
