import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "FUCKNOVELPIA"
    versionCode = 12
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://fucknovelpia.com"
        id = 4776466639710929174L
    }

    deeplink {
        host("fucknovelpia.com")
        path("/novel/..*")
    }
}
