import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Kakuyomu"
    versionCode = 3
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://kakuyomu.jp"
        lang = "ja"
    }

    deeplink {
        path("/..*")
    }
}
