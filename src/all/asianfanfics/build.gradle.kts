import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Asianfanfics"
    versionCode = 1
    contentWarning = ContentWarning.MIXED

    source {
        lang = "all"
        baseUrl = "https://www.asianfanfics.com"
    }

    deeplink {
        path("/story/view/..*")
    }
}
