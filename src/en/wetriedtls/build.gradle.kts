import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "WeTried Translations"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://wetriedtls.com"
    }

    deeplink {
        host("wetriedtls.com")
        path("/series/..*")
    }
}
