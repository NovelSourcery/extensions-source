import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Helheim Scans"
    versionCode = 3
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        name = "Helheim Scans"
        lang = "en"
        baseUrl = "https://helheimscans.net"
        id = 6607150196856149616L
    }

    deeplink {
        host("helheimscans.net")
        path("/..*")
    }

    deeplink {
        host("helioscans.com")
        path("/series/..*")
    }
}
