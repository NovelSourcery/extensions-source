import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "FUCKNOVELPIA"
    versionCode = 13
    contentWarning = ContentWarning.MIXED

    source {
        lang = "en"
        baseUrl = "https://fucknovelpia.com"
        id = 4776466639710929174L
    }

    deeplink {
        path("/novel/..*")
    }
}
