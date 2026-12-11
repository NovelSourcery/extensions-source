import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelsOnline"
    versionCode = 3
    contentWarning = ContentWarning.SAFE

    source {
        baseUrl = "https://www.novelsonline.org"
        lang = "en"
    }

    deeplink {
        host("novelsonline.org")
        host("www.novelsonline.org")
        path("/..*")
    }
}
