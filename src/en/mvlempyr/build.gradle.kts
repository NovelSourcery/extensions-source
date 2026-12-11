import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "MVLEMPYR"
    versionCode = 9
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.mvlempyr.io"
    }

    deeplink {
        host("www.mvlempyr.io")
        path("/novel/..*")
    }
}
