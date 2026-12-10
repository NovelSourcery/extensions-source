plugins {
    alias(kei.plugins.multisrc)
}

keiyoushi {
    baseVersionCode = 10
}

dependencies {
    implementation(project(":lib:chapterutils"))
}
