import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Lupus-sensei Translations"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.lupus-sensei.com"
    }

    deeplink {
        host("www.lupus-sensei.com")
        path("/p/..*")
        path("/20..*")
    }
}
