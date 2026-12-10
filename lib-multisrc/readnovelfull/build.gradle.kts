plugins {
    alias(kei.plugins.multisrc)
}

keiyoushi {
    baseVersionCode = 15
}

dependencies {
    implementation(project(":lib:chapterutils"))
}
