import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "IndraTranslations"
    versionCode = 5
    contentWarning = ContentWarning.SAFE

    source {
        name = "Indra Translations"
        baseUrl = "https://indratranslations.com"
        lang = "en"
    }

    deeplink {
        host("indratranslations.com")
        path("/..*")
    }
}
