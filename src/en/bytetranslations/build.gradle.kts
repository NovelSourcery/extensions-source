import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Byte Translations"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://bytetranslations.com"
    }

    deeplink {
        host("bytetranslations.com")
        path("/novel/..*")
    }
}
