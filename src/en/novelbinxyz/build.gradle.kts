import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Novel Bin (xyz)"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelbin.xyz"
    }

    deeplink {
        host("novelbin.xyz")
        path("/novel/..*")
        path("/read/..*")
    }
}
