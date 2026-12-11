import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Quotev"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://www.quotev.com"
        lang = "all"
    }

    deeplink {
        path("/..*")
    }
}
