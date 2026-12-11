import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Ranobes"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://ranobes.net"
    }

    deeplink {
        host("ranobes.net")
        path("/novels/..*")
    }
}
