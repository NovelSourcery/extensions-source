import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "JadeScrolls"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://jadescrolls.com"
    }

    deeplink {
        host("jadescrolls.com")
        path("/novel/..*")
    }
}
