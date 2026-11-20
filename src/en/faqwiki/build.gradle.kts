import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Faq Wiki"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "1.6"

    source {
        lang = "en"
        baseUrl = "https://faqwiki.xyz"
    }

    deeplink {
        host("faqwiki.xyz")
        path("/..*")
    }
}
