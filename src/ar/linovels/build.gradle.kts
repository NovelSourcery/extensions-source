import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Linovels"
    versionCode = 3
    contentWarning = ContentWarning.SAFE

    source {
        name = "Linovels"
        lang = "ar"
        baseUrl = "https://linovels.com"
    }

    deeplink {
        path("/..*")
    }
}
