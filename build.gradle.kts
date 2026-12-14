import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = property("GROUP") as String
version = property("VERSION_NAME") as String

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation(kotlin("test-junit"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Kotlin 2.3 metadata, so apps on Kotlin 2.2 or later can use the library.
        languageVersion.set(KotlinVersion.KOTLIN_2_3)
        apiVersion.set(KotlinVersion.KOTLIN_2_3)
        // Compile against the JDK 11 API, so nothing newer (java.net.http excluded too) slips in.
        freeCompilerArgs.add("-Xjdk-release=11")
    }
    sourceSets {
        main {
            // Written by portos-sdkgen (scripts/generate.sh); never edit by hand.
            kotlin.srcDir("src/generated/kotlin")
        }
    }
}

tasks.test {
    useJUnit()
    // LiveTest runs only when PORTOS_ACCESS_TOKEN is set; it skips itself otherwise.
    testLogging {
        events("failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// examples/ compiles with every build; run them with ./gradlew -q listEndpoints / controlSimulator.
val examples: SourceSet = sourceSets.create("examples") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}
kotlin.sourceSets.getByName("examples").kotlin.srcDir("examples")
tasks.check { dependsOn("compileExamplesKotlin") }
for ((task, main) in listOf("listEndpoints" to "examples.ListEndpointsKt", "controlSimulator" to "examples.ControlSimulatorKt")) {
    tasks.register<JavaExec>(task) {
        group = "examples"
        classpath = examples.runtimeClasspath
        mainClass.set(main)
    }
}

tasks.jar {
    manifest {
        attributes("Implementation-Title" to "portos", "Implementation-Version" to project.version)
    }
}

mavenPublishing {
    configure(KotlinJvm(javadocJar = JavadocJar.Empty(), sourcesJar = SourcesJar.Sources()))
    // Maven Central through the Central Portal. Credentials come from ORG_GRADLE_PROJECT_mavenCentralUsername /
    // ORG_GRADLE_PROJECT_mavenCentralPassword, set by release.yml from repository secrets.
    publishToMavenCentral(automaticRelease = true)
    // Coordinates come from GROUP, POM_ARTIFACT_ID and VERSION_NAME in gradle.properties.
    // Sign only when a key is present, so JitPack and publishToMavenLocal work without one.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }
    pom {
        name.set("Port OS Kotlin SDK")
        description.set("Kotlin/JVM and Android client for the Port OS API, generated from the Port OS contract.")
        inceptionYear.set("2026")
        url.set("https://github.com/portpowered/portos-kotlin")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("portpowered")
                name.set("Port OS")
                url.set("https://github.com/portpowered")
            }
        }
        scm {
            url.set("https://github.com/portpowered/portos-kotlin")
            connection.set("scm:git:https://github.com/portpowered/portos-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/portpowered/portos-kotlin.git")
        }
    }
}
