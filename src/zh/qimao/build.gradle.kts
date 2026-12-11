import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Qimao"
    versionCode = 4
    contentWarning = ContentWarning.SAFE

    source {
        baseUrl = "https://www.qimao.com"
        lang = "zh"
    }

    deeplink {
        path("/..*")
    }
}
