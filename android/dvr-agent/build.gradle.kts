plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core-model"))
    implementation(project(":core-player-api"))
    implementation(project(":core-data"))
    implementation(project(":core-vm"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.sqlite.bundled)
    implementation(libs.okhttp)
    implementation(libs.jna)
    implementation(libs.jna.platform)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

application {
    mainClass.set("com.dialbird.app.windows.agent.DvrAgentMainKt")
}

// Test fixtures (including code that opens new stores internally) must never create
// accounts in a developer's Keychain or Secret Service.
tasks.withType<Test>().configureEach {
    val vaultRoot = layout.buildDirectory.dir("tmp/agent-vault-tests").get().asFile
    doFirst { vaultRoot.mkdirs() }
    systemProperty("java.io.tmpdir", vaultRoot.absolutePath)
    systemProperty("dialbird.test.vaultRoot", vaultRoot.absolutePath)
}

tasks.withType<JavaExec>().configureEach {
    // Allow integration tests / CLI runs to pass custom data dir or test flags.
    systemProperty("file.encoding", "UTF-8")
}
