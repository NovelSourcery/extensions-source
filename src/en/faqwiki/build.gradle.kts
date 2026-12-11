import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "Faq Wiki"
    versionCode = 2
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://faqwiki.xyz"
    }

    deeplink {
        host("faqwiki.xyz")
        path("/..*")
    }
}
