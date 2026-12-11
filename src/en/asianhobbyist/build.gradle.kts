import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Asian Hobbyist"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.asianhobbyist.com"
    }

    deeplink {
        host("www.asianhobbyist.com")
        host("asianhobbyist.com")
        path("/series/..*")
    }
}
