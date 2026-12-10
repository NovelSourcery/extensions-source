import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "ReChapters"
    versionCode = 3
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://www.rechapters.com"
        lang = "en"
    }

    deeplink {
        host("www.rechapters.com")
        path("/book/..*")
    }
}
