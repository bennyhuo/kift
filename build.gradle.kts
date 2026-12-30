import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask.FailureLevel
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.util.Properties

plugins {
    java
    kotlin("jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun normalizeStudioAppDir(path: String): File {
    val raw = File(path.trim()).absoluteFile
    return if (raw.name == "Contents" && raw.parentFile?.name?.endsWith(".app") == true) {
        raw.parentFile
    } else {
        raw
    }
}

val forceRemoteIde: Boolean = providers.gradleProperty("useRemoteIde")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(providers.environmentVariable("CI").map { it.equals("true", ignoreCase = true) })
    .getOrElse(false)

val studioAppDir: File? = if (forceRemoteIde) {
    null
} else {
    val userHome = System.getProperty("user.home")
    val explicitCandidates = listOfNotNull(
        providers.gradleProperty("studioPath").orNull,
        localProps.getProperty("studioPath"),
        System.getenv("STUDIO_HOME"),
    )
    val defaultCandidates = listOf(
        "$userHome/Applications/Android Studio.app",
        "/Applications/Android Studio.app",
        "$userHome/Applications/Android Studio Rabbit 3 2026.2.3.app",
    )
    (explicitCandidates + defaultCandidates)
        .map(::normalizeStudioAppDir)
        .firstOrNull { it.exists() }
}

val studioContentsDir: File? = studioAppDir?.let { dir ->
    File(dir, "Contents").let { if (it.isDirectory) it else dir }
}
val studioJbrHome: File? = studioContentsDir?.let { File(it, "jbr/Contents/Home") }?.takeIf { it.isDirectory }
extra["studioJbrHome"] = studioJbrHome

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
        if (studioAppDir != null) {
            localPlatformArtifacts()
        }
    }
}

dependencies {
    intellijPlatform {
        val localStudio = studioAppDir
        if (localStudio != null) {
            local(localStudio)
        } else {
            intellijIdea(providers.gradleProperty("ciPlatformVersion").orElse("2026.2"))
        }
        bundledPlugin("org.jetbrains.kotlin")
        bundledPlugin("com.intellij.java")
        bundledModule("intellij.platform.lsp")
        bundledModule("intellij.platform.smRunner")
        bundledModule("intellij.platform.testRunner")
    }
    testImplementation("junit:junit:4.13.2")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(21)
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:deprecation", "-Xlint:unchecked"))
    if (JavaVersion.current() < JavaVersion.VERSION_25 && studioJbrHome != null) {
        options.isFork = true
        options.forkOptions.javaHome = studioJbrHome
    }
}

tasks.withType<KotlinCompile>().configureEach {
    if (JavaVersion.current() < JavaVersion.VERSION_25 && studioJbrHome != null) {
        kotlinJavaToolchain.jdk.use(studioJbrHome.absolutePath, JavaVersion.VERSION_25)
    }
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        freeCompilerArgs.addAll(listOf("-Xjsr305=strict", "-jvm-default=no-compatibility"))
    }
}

tasks.withType<Test>().configureEach {
    useJUnit()
    if (JavaVersion.current() < JavaVersion.VERSION_25 && studioJbrHome != null && File(studioJbrHome, "bin/java").isFile) {
        executable(File(studioJbrHome, "bin/java").absolutePath)
    }
}

val nativeE2ESourceSet = sourceSets.create("nativeE2E") {
    java.srcDir("src/nativeE2E/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().compileClasspath
    runtimeClasspath += output + compileClasspath + sourceSets.test.get().runtimeClasspath
}

kotlin.target.compilations.getByName("nativeE2E").associateWith(
    kotlin.target.compilations.getByName("main")
)

tasks.register<Test>("testNativeE2E") {
    description = "Runs Tier 1 real Apple toolchain E2E tests (xcodebuild, simctl, lldb-dap, sourcekit-lsp) against sample/."
    group = "verification"
    testClassesDirs = nativeE2ESourceSet.output.classesDirs
    classpath = nativeE2ESourceSet.runtimeClasspath
    useJUnit()
    systemProperty("kift.repoRoot", rootDir.absolutePath)
    systemProperty("kift.artifactsDir", layout.buildDirectory.dir("e2e-artifacts").get().asFile.absolutePath)
    testLogging {
        events("passed", "skipped", "failed", "standardOut", "standardError")
        showStandardStreams = true
    }
    outputs.upToDateWhen { false }
}

intellijPlatform {
    pluginConfiguration {
        id.set("com.bennyhuo.kift")
        name.set(providers.gradleProperty("pluginName"))
        version.set(providers.gradleProperty("pluginVersion"))
        ideaVersion {
            sinceBuild.set(providers.gradleProperty("pluginSinceBuild"))
            untilBuild.set(providers.gradleProperty("pluginUntilBuild"))
        }
    }
    pluginVerification {
        failureLevel.set(
            listOf(
                FailureLevel.COMPATIBILITY_PROBLEMS,
                FailureLevel.INVALID_PLUGIN,
                FailureLevel.MISSING_DEPENDENCIES,
                FailureLevel.INTERNAL_API_USAGES,
                FailureLevel.OVERRIDE_ONLY_API_USAGES,
                FailureLevel.NON_EXTENDABLE_API_USAGES,
            )
        )
        ides {
            val localStudio = studioAppDir
            if (localStudio != null) {
                local(localStudio)
                val ideaDir = File(System.getProperty("user.home"), "Applications/IntelliJ IDEA.app")
                if (ideaDir.exists()) {
                    local(ideaDir)
                }
            } else {
                recommended()
            }
        }
    }
    signing {
        certificateChain.set(providers.environmentVariable("CERTIFICATE_CHAIN").map { it.trim() }.filter { it.isNotEmpty() })
        privateKey.set(providers.environmentVariable("PRIVATE_KEY").map { it.trim() }.filter { it.isNotEmpty() })
        password.set(providers.environmentVariable("PRIVATE_KEY_PASSWORD").map { it.trim() }.filter { it.isNotEmpty() })
    }
    publishing {
        token.set(providers.environmentVariable("PUBLISH_TOKEN").map { it.trim() }.filter { it.isNotEmpty() })
        channels.set(
            providers.gradleProperty("publishChannel")
                .map { ch -> ch.split(",").map { it.trim() }.filter { it.isNotEmpty() } }
                .orElse(listOf("default"))
        )
    }
    buildSearchableOptions.set(false)
}

intellijPlatformTesting {
    runIde {
        register("runIdeE2E") {
            sandboxDirectory = layout.buildDirectory.dir("e2e-sandbox")
            prepareSandboxTask {
                dependsOn(":ide-driver:jar")
                from(project(":ide-driver").tasks.named("jar")) {
                    into("kift-ide-driver/lib")
                }
            }
            task {
                val readyFile = providers.gradleProperty("kiftE2EReadyFile")
                    .orElse(layout.buildDirectory.file("e2e-artifacts/ide-ready.json").map { it.asFile.absolutePath })
                val projectPath = providers.gradleProperty("kiftE2EProject")
                    .orElse(rootDir.resolve("sample").absolutePath)
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dkift.e2e.readyFile=${readyFile.get()}",
                        "-Didea.trust.all.projects=true",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                        "-Dide.show.tips.on.startup.default.value=false",
                        "-Dnosplash=true",
                        "-Dapple.awt.UIElement=false"
                    )
                }
                args(projectPath.get())
            }
        }
    }
}

tasks.register<Exec>("testIdeE2E") {
    description = "Runs Tier 2 real Android Studio sandbox E2E verification and captures HiDPI Showcase screenshots."
    group = "verification"
    workingDir = rootDir
    commandLine("python3", "scripts/kift_e2e.py", "ide")
}
