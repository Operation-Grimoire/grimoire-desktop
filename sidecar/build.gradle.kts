plugins {
    kotlin("jvm") version "2.2.10"
    application
}

val extensionsApiVersion = providers.gradleProperty("extensionsApiVersion").orElse("1.6.0")
// Pinned to one immutable build of reading-core, never the moving 1.0.0-SNAPSHOT. reading-core has no
// release tags yet, so this is the timestamped snapshot that GitHub Packages stores for one master build:
// Operation-Grimoire/grimoire@0c99232 (#512: the HTTP remote, retries of refused edits, and the service's
// text limits). Move it on purpose, together with the code that uses the new API. -PreadingCoreVersion=... still overrides it for local work.
val pinnedReadingCore = "1.0.0-20261215.033147-7"
val readingCoreVersion = providers.gradleProperty("readingCoreVersion").orElse(pinnedReadingCore)
val jsonVersion = "20240303"
// Reserved for Grimoire Cloud sign-in: -Pgrimoire.cloudAuth=true. It only sets HostRuntime.cloudAuth, which nothing
// reads yet, and it must never be what decides whether a build needs a repository that is not public.
val cloudAuth = providers.gradleProperty("grimoire.cloudAuth").map { it.toBooleanStrict() }.orElse(false)

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

allprojects {
    configurations.all {
        resolutionStrategy.cacheChangingModulesFor(0, "seconds")
    }
}

dependencies {
    implementation("io.grimoire:reading-core:${readingCoreVersion.get()}")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.grimoire:browser-sessions-core:0.1.0")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("org.json:json:$jsonVersion") {
        version { strictly(jsonVersion) }
    }
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    // The operating system's secret storage, for CloudSessionStore.
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("net.java.dev.jna:jna-platform:5.19.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}

application {
    mainClass.set("io.grimoire.desktop.DaemonMainKt")
}

tasks.processResources {
    inputs.property("hostApi", extensionsApiVersion)
    inputs.property("jsonVersion", jsonVersion)
    inputs.property("cloudAuth", cloudAuth)
    val api = extensionsApiVersion.get()
    val cloud = cloudAuth.get()
    val jsonCoord = "org.json:json:$jsonVersion"
    filesMatching("host.properties") {
        expand("apiVersion" to api, "jsonCoordinate" to jsonCoord, "cloudAuth" to cloud)
    }
}

// The tests against the sync service itself run only where this names its local build (README, "Sync").
// It is an input, so naming another binary, or building it again, runs the tests again.
tasks.withType<Test>().configureEach {
    val service = providers.environmentVariable("GRIMOIRE_SYNC_SERVICE").orElse("")
    inputs.property("syncService", service)
    // A test that could not run here has to show in the log, or it looks like one that passed.
    testLogging.events("skipped", "failed")
    inputs.property("testSecretStorage", providers.environmentVariable("GRIMOIRE_TEST_SECRET_STORAGE").orElse(""))
    systemProperty("grimoire.cloudAuth", cloudAuth.get())
    inputs.files(service.map { if (it.isBlank()) emptyList() else listOf(it) }).withPropertyName("syncServiceBinary")
}
