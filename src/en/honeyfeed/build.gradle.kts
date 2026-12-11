import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Honeyfeed"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.honeyfeed.fm"
    }

    deeplink {
        host("www.honeyfeed.fm")
        path("/novels/..*")
    }
}
