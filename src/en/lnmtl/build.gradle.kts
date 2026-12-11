import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LNMTL"
    versionCode = 7
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://lnmtl.com"
    }

    deeplink {
        host("lnmtl.com")
        path("/novel/..*")
    }
}
