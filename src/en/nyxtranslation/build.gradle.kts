import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NyX Translation"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://nyx-translation.com"
    }

    deeplink {
        host("nyx-translation.com")
        path("/..*")
    }
}
