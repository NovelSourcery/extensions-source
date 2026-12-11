import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Sunovels"
    versionCode = 9
    contentWarning = ContentWarning.SAFE

    source {
        lang = "ar"
        baseUrl = "https://sunovels.com"
    }

    deeplink {
        host("sunovels.com")
        path("/novel/..*")
    }
}
