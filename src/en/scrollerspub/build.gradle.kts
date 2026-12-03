import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "ScrollersPub"
    versionCode = 1
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    source {
        lang = "en"
        baseUrl = "https://www.scrollerspub.com"
    }

    deeplink {
        host("www.scrollerspub.com")
        host("scrollerspub.com")
        path("/novel/..*")
    }
}
