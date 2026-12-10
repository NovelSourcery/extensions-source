import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "KuuPress"
    versionCode = 12
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://kuupress.com"
    }

    deeplink {
        host("kuupress.com")
        path("/read/..*")
        path("/novel/..*")
    }
}
