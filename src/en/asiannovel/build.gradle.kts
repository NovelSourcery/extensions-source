import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "AsianNovel"
    versionCode = 10
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://www.asianovel.net"
    }

    deeplink {
        host("www.asianovel.net")
        path("/story/..*")
    }
}
