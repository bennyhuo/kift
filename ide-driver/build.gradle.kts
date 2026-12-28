import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    java
    kotlin("jvm")
}

repositories {
    mavenCentral()
}

// Test-only companion plugin loaded exclusively into the `runIdeE2E` sandbox.
// Never packaged into Kift's production distribution (`buildPlugin`).
dependencies {
    compileOnly(rootProject)
    compileOnly(files(rootProject.sourceSets.main.get().compileClasspath))
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<KotlinCompile>().configureEach {
    val studioJbrHome = rootProject.extra["studioJbrHome"] as? File
    if (JavaVersion.current() < JavaVersion.VERSION_25 && studioJbrHome != null && studioJbrHome.isDirectory) {
        kotlinJavaToolchain.jdk.use(studioJbrHome.absolutePath, JavaVersion.VERSION_25)
    }
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}
