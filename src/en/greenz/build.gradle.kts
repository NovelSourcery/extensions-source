import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Greenz"
    versionCode = 3
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://greenz.com"
        lang = "en"
    }

    deeplink {
        host("greenz.com")
        path("/..*")
    }
}
