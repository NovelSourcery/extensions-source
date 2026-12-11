import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Atsumaru Novels"
    versionCode = 3
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://atsu.moe"
    }

    deeplink {
        host("atsu.moe")
        path("/novel/..*")
    }
}
