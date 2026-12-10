// A standalone JVM build for testing the tunnel code off the phone. It is
// deliberately not part of the root build: the tool module's dependencies stay
// exactly what the Light SDK allows, and this harness can pull in whatever the
// tests need. Run it with: gradle -p ci/wg-harness test
rootProject.name = "wg-harness"

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
