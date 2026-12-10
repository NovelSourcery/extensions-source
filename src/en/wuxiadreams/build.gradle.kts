import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "WuxiaDreams"
    versionCode = 7
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://wuxiadreams.com"
    }

    deeplink {
        host("wuxiadreams.com")
        path("/novel/..*")
    }
}
