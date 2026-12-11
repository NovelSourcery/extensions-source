import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Fenrirealm"
    versionCode = 19
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://fenrirealm.com"
    }

    deeplink {
        host("fenrirealm.com")
        path("/series/..*")
    }
}
