import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The oldest Kotlin a consumer may use (README "Requirements"); keep in step with minConsumerKotlin in ../build.gradle.kts.
plugins {
    kotlin("jvm") version "2.0.21"
    application
}

val sdkVersion: String = providers.gradleProperty("portosVersion").orNull
    ?: file("../gradle.properties").readLines().first { it.startsWith("VERSION_NAME=") }.substringAfter("=")
// -PportosCoordinates=com.github.portpowered:portos-kotlin:v0.1.1 checks the JitPack build of a tag.
val coordinates: String = providers.gradleProperty("portosCoordinates").orNull ?: "com.portoperatingsystem:portos:$sdkVersion"

dependencies {
    implementation(coordinates)
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        allWarningsAsErrors.set(true)
    }
}

application {
    mainClass.set("MainKt")
}

// The SDK must not drag in a newer Kotlin stdlib: that is what breaks older compilers ("can read versions up to ...").
val checkStdlib by tasks.registering {
    val stdlib = configurations.runtimeClasspath.map { cp ->
        cp.incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
            .filter { it.group == "org.jetbrains.kotlin" && it.name.startsWith("kotlin-stdlib") }
            .map { "${it.name}:${it.version}" }
    }
    doLast {
        val found = stdlib.get()
        println("Resolved: ${found.joinToString()}")
        val newer = found.filterNot { it.substringAfter(":").startsWith("2.0.") || it.substringAfter(":").startsWith("1.") }
        check(newer.isEmpty()) { "portos-kotlin pulls a Kotlin stdlib newer than 2.0.x: $newer" }
    }
}
tasks.named("compileKotlin") { dependsOn(checkStdlib) }
