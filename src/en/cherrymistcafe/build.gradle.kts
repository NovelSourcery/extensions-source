import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Cherry Mist Cafe"
    versionCode = 2
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://cherrymist.cafe"
    }

    deeplink {
        host("cherrymist.cafe")
        path("/story/..*")
        path("/chapter/..*")
    }
}
