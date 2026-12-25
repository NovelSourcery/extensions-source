import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Zeus Translations"
    versionCode = 1
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://zeustranslations.blogspot.com"
    }

    deeplink {
        host("zeustranslations.blogspot.com")
        path("/20..*")
    }
}
