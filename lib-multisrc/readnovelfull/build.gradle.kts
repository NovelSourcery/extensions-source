plugins {
    alias(kei.plugins.multisrc)
}

keiyoushi {
    baseVersionCode = 15
    libVersion = "1.6"
}

dependencies {
    implementation(project(":lib:chapterutils"))
}
