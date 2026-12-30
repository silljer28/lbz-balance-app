// Standalone build that compiles the app's core package (no Android) and tests it.
// Run from the repo root:  gradle -p coretest test
pluginManagement {
    repositories { mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories { mavenCentral() }
}
rootProject.name = "coretest"
