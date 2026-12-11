import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Inkitt"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.inkitt.com"
    }

    deeplink {
        host("www.inkitt.com")
        path("/stories/..*")
    }
}
