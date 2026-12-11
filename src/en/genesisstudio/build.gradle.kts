import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(ns.plugins.extension)
}

keiyoushi {
    name = "GenesisStudio"
    versionCode = 6
    contentWarning = ContentWarning.SAFE

    source {
        lang = "en"
        baseUrl = "https://genesistudio.com"
    }

    deeplink {
        host("genesistudio.com")
        path("/novels/..*")
    }
}
