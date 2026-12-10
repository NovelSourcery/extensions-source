import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Sainokan TLS"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://sainokantls.com"
    }

    deeplink {
        host("sainokantls.com")
        path("/novel/..*")
    }
}
