import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "RPGNovels"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://rpgnovels.com"
    }

    deeplink {
        host("rpgnovels.com")
        path("/..*")
    }
}
