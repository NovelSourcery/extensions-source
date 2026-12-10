import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LeafStudio"
    versionCode = 7
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://leafstudio.site"
    }

    deeplink {
        host("leafstudio.site")
        path("/..*")
    }
}
