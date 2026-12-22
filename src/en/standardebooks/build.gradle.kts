import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Standard Ebooks"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://standardebooks.org"
    }

    deeplink {
        path("/ebooks/..*/..*")
    }
}
