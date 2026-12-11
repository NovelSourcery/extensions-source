import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "PenguinSquad"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://penguin-squad.com"
    }

    deeplink {
        host("penguin-squad.com")
        path("/novels/..*")
    }
}
