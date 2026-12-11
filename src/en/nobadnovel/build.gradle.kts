import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "NoBadNovel"
    versionCode = 5
    contentWarning = ContentWarning.SAFE

    source {
        baseUrl = "https://www.nobadnovel.com"
        lang = "en"
    }

    deeplink {
        path("/..*")
    }
}
