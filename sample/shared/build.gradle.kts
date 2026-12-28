import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    kotlin("multiplatform")
}

kotlin {
    val iosTargets = listOf(
        iosSimulatorArm64(),
        iosArm64()
    )

    iosTargets.forEach { target: KotlinNativeTarget ->
        target.binaries.framework {
            baseName = "KiftShared"
            isStatic = true
        }
        target.compilations.getByName("main") {
            cinterops.create("KiftNativeBridge") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/KiftNativeBridge.def"))
                includeDirs.allHeaders(rootProject.file("iosApp/NativeBridge"))
            }
        }
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
