import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Light Novel Translations"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://lightnovelstranslations.com"
    }

    deeplink {
        host("lightnovelstranslations.com")
        path("/novel/..*")
    }
}
