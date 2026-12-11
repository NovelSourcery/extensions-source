plugins {
    alias(kei.plugins.multisrc)
}

keiyoushi {
    baseVersionCode = 11
}

dependencies {
    implementation(project(":lib:chapterutils"))
}
