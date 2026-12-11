import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "NovelRest"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://novelrest.vercel.app"
    }

    deeplink {
        host("novelrest.vercel.app")
        path("/novels/..*")
    }
}
