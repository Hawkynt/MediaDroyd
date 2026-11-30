// Casting to a Chromecast without Google Play services (README "Screens and TV"): the Cast protocol (CastV2) spoken by
// the app itself, and the little web server the Chromecast fetches the file from. Plain JVM — java.net and
// javax.net.ssl are on every platform —, so it is tested without a device.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.serialization.json)
    testImplementation(libs.junit)
}
