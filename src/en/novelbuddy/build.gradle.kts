import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelBuddy"
    versionCode = 12
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelbuddy.me"
    }

    deeplink {
        host("novelbuddy.me")
        path("/..*")
    }
}
