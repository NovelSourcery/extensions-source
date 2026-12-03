import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LightNovelPlus"
    pkgName = "en.lightnovelplus"
    versionCode = 2
    contentWarning = ContentWarning.MIXED
    libVersion = "1.6"

    listOf("en", "id").forEach { language ->
        source {
            lang = language
            baseUrl = "https://lightnovelplus.com"
        }
    }

    deeplink {
        host("lightnovelplus.com")
        host("www.lightnovelplus.com")
        path("/en/detail/..*")
        path("/id/detail/..*")
        path("/book/..*")
    }
}
