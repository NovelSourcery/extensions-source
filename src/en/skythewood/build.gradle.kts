import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Skythewood Translations"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        lang = "en"
        baseUrl = "https://skythewood.blogspot.com"
    }

    deeplink {
        host("skythewood.blogspot.com")
        host("skythewood.blogspot.sg")
        path("/p/..*")
    }
}
