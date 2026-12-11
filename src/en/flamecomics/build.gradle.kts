import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "FlameComics"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://flamecomics.xyz"
    }

    deeplink {
        host("flamecomics.xyz")
        path("/novel/..*")
    }
}
