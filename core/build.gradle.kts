plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin { jvmToolchain(21) }

dependencies {
    api(libs.powersync.core)
    api(libs.ktor.client.core)
    api(libs.coroutines.core)
    api(libs.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.coroutines.test)
}

// Task 13: the default-stream probe (a JVM main against the LOCAL wger stack; not part of the gate).
val e2e: SourceSet = sourceSets.create("e2e") {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations[e2e.implementationConfigurationName].extendsFrom(configurations.api.get())
dependencies {
    add(e2e.implementationConfigurationName, libs.ktor.client.okhttp)
}
tasks.register<JavaExec>("defaultStreamProbe") {
    group = "verification"
    description = "Prints the device-source measurement rows a phone (default streams only) receives; " +
        "--args=\"--user U --token-file F\"."
    classpath = e2e.runtimeClasspath
    mainClass.set("io.github.barkerd427.wgerwear.core.e2e.DefaultStreamProbeKt")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
}
