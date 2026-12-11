import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "ORV Reader"
    versionCode = 3
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://orv.pages.dev"
    }

    deeplink {
        path("/stories/..*")
    }
}
