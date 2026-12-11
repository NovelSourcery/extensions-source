import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Requiem Translations"
    versionCode = 11
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://requiemtls.com"
    }

    deeplink {
        host("requiemtls.com")
        path("/series/..*")
        path("/..*-episode-..*")
    }
}
