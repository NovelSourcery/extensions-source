import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "ReadFromNet"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://readfrom.net"
    }

    deeplink {
        host("readfrom.net")
        path("/..*")
    }
}
