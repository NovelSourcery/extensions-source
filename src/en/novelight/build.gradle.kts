import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Novelight"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelight.net"
    }

    deeplink {
        host("novelight.net")
        path("/book/..*")
    }
}
