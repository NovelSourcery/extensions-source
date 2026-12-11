import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "WordExcerpt"
    versionCode = 8
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://wordexcerpt.com"
    }

    deeplink {
        host("wordexcerpt.com")
        path("/..*")
    }
}
