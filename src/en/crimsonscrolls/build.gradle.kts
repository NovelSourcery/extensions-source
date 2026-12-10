import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Crimson Scrolls"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://crimsonscrolls.net"
    }

    deeplink {
        host("crimsonscrolls.net")
        path("/novel/..*")
    }
}
