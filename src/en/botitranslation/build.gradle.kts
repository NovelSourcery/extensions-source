import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "BotiTranslation"
    versionCode = 3
    contentWarning = ContentWarning.SAFE

    source {
        name = "Boti Translation"
        baseUrl = "https://botitranslation.com"
        lang = "en"
    }

    deeplink {
        host("botitranslation.com")
        path("/..*")
    }
}
