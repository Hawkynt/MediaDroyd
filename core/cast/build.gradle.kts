// Casting to a Chromecast without Google Play services (README "Screens and TV"): the Cast protocol (CastV2) spoken by
// the app itself, and the little web server the Chromecast fetches the file from. Plain JVM — java.net and
// javax.net.ssl are on every platform —, so it is tested without a device.
plugins {
    alias(libs.plugins.kotlin.jvm)
    // A Chromecast for the tests (src/testFixtures): testImplementation(testFixtures(project(":core:cast"))).
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.serialization.json)
    implementation(libs.mp4parser.streaming)
    // The fake speaks JSON at its callers: they read what it heard.
    testFixturesApi(libs.serialization.json)
    testImplementation(libs.junit)
}
