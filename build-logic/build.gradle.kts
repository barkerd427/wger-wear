plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "io.github.barkerd427.wgerwear"

kotlin { jvmToolchain(21) }

dependencies {
    testImplementation(libs.junit)
}
