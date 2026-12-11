import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "NovelsPl"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        name = "Novels.pl"
        baseUrl = "https://www.novels.pl"
        lang = "en"
    }

    deeplink {
        path("/..*")
    }
}
