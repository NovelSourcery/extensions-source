import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Novel Archive"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelarchive.st"
    }

    deeplink {
        host("novelarchive.st")
        host("novelarchive.cc")
        path("/..*")
    }
}
