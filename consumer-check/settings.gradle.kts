// A separate build: an app on the oldest Kotlin portos-kotlin supports, using the published artifact.
// Gradle 8 (its own wrapper), because Kotlin 2.0's Gradle plugin predates Gradle 9.
rootProject.name = "portos-consumer-check"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        // -PportosRepo=https://jitpack.io resolves a released tag; the default is ./gradlew publishToMavenLocal.
        val portosRepo = providers.gradleProperty("portosRepo").orNull
        if (portosRepo == null) mavenLocal() else maven(portosRepo)
        mavenCentral()
    }
}
