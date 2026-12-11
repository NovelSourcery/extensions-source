plugins {
    alias(kei.plugins.multisrc)
}

keiyoushi {
    baseVersionCode = 16
}

dependencies {
    implementation(project(":lib:chapterutils"))
}
