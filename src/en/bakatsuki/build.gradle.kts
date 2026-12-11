import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Baka-Tsuki"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.baka-tsuki.org"
    }

    deeplink {
        host("www.baka-tsuki.org")
        path("/project/..*")
    }
}
