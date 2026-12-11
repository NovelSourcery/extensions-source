import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Reigokai Translations"
    versionCode = 4
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://reigokaitranslations.com"
    }

    deeplink {
        host("reigokaitranslations.com")
        path("/..*")
    }
}
