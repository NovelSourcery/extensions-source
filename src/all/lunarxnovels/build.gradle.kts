import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "LunarX Novels"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    listOf("all", "en", "id", "tl").forEach { language ->
        source {
            lang = language
            baseUrl = "https://lunarx.cz"
        }
    }

    deeplink {
        host("lunarx.cz")
        host("lunarx.to")
        path("/novel/..*")
    }
}
