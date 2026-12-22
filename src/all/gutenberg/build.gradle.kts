import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Project Gutenberg"
    versionCode = 1
    contentWarning = ContentWarning.SAFE

    listOf("all", "fr", "de", "es", "it", "nl", "fi", "pt").forEach { language ->
        source {
            lang = language
            baseUrl = "https://www.gutenberg.org"
        }
    }

    deeplink {
        path("/ebooks/..*")
    }
}
