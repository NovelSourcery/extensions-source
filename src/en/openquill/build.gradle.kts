import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "OpenQuill"
    versionCode = 3
    contentWarning = ContentWarning.MIXED

    source {
        baseUrl = "https://openquill.net"
        lang = "en"
    }

    deeplink {
        path("/..*")
    }
}
