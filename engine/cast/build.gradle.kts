// The playback engine for a Chromecast (README "Screens and TV"): PlaybackEngine over a CastSession, the file served
// by CastServer. Plain JVM, so it is tested without a device against :core:cast's FakeChromecast.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":engine:api"))
    api(project(":core:cast"))
    testImplementation(testFixtures(project(":core:cast")))
    testImplementation(libs.junit)
}
