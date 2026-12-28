package com.bennyhuo.kift.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class SwiftPackageReaderTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun parsesDumpPackageJsonCorrectly() {
        val json = """
            {
              "name": "SampleKit",
              "platforms": [
                {"platformName": "ios", "version": "13.0"}
              ],
              "targets": [
                {
                  "name": "Sample-Core",
                  "type": "regular",
                  "path": "CustomSrc",
                  "sources": ["Keep.swift"],
                  "exclude": ["Ignored"],
                  "dependencies": [{"byName": ["Logging", null]}]
                },
                {
                  "name": "SampleBinary",
                  "type": "binary"
                }
              ],
              "dependencies": [
                {"fileSystem": [{"identity": "local", "path": "../LocalDep"}]},
                {"sourceControl": [{"identity": "swift-log", "location": {"remote": [{"urlString": "https://github.com/apple/swift-log.git"}]}}]}
              ]
            }
        """.trimIndent()
        val manifest = SwiftPackageReader.parseDumpJson(json)
        assertTrue(manifest.fromDump)
        assertEquals("SampleKit", manifest.name)
        assertEquals("iphonesimulator", manifest.sdkPlatform)
        assertEquals("13.0", manifest.deploymentTarget)
        assertEquals(2, manifest.targets.size)
        assertEquals("Sample-Core", manifest.targets[0].name)
        assertEquals(setOf("Logging"), manifest.targets[0].dependencies)
        assertEquals(2, manifest.dependencies.size)
        assertEquals("../LocalDep", manifest.dependencies[0].path)
        assertEquals("https://github.com/apple/swift-log.git", manifest.dependencies[1].url)
    }

    @Test
    fun readsSwiftPackageWithExcludesLocalAndCheckoutDeps() {
        val root = temp.root.toPath().toRealPath()
        val app = root.resolve("App")
        val core = root.resolve("Core")
        val manifest = write(
            app.resolve("Package.swift"),
            """
            // swift-tools-version: 5.9
            import PackageDescription
            let package = Package(
                name: "App",
                dependencies: [
                    .package(path: "../Core"),
                    .package(url: "https://example.invalid/Existing.git", from: "1.0.0"),
                    .package(url: "https://example.invalid/Missing.git", from: "1.0.0")
                ],
                targets: [
                    .target(
                        name: "App",
                        dependencies: [.product(name: "CoreAPI", package: "Core"), "Existing"],
                        path: "Custom",
                        exclude: ["Ignored"],
                        sources: ["Files", "Ignored/No.swift"]
                    )
                ]
            )
            """.trimIndent()
        )
        val keep = write(app.resolve("Custom/Files/Main.swift"), "import Core\nfunc demo() {}\n")
        val ignored = write(app.resolve("Custom/Ignored/No.swift"), "func invisible() {}\n")
        val unlisted = write(app.resolve("Custom/Unlisted.swift"), "func unlisted() {}\n")

        write(
            core.resolve("Package.swift"),
            """
            // swift-tools-version: 5.9
            import PackageDescription
            let package = Package(
                name: "Core",
                products: [.library(name: "CoreAPI", targets: ["Core"])],
                targets: [.target(name: "Core")]
            )
            """.trimIndent()
        )
        val coreSwift = write(core.resolve("Sources/Core/Core.swift"), "public func make() {}\n")

        val checkout = app.resolve(".build/checkouts/Existing")
        write(
            checkout.resolve("Package.swift"),
            """
            // swift-tools-version: 5.9
            import PackageDescription
            let package = Package(name: "Existing", targets: [.target(name: "Existing")])
            """.trimIndent()
        )
        val existingSwift = write(checkout.resolve("Sources/Existing/Existing.swift"), "public func ping() {}\n")

        val snapshot = AppleWorkspaceModel.read(manifest)
        assertEquals(AppleWorkspaceModel.Kind.SWIFT_PACKAGE, snapshot.kind)
        assertTrue(snapshot.ownsFile(keep))
        assertTrue(snapshot.ownsFile(coreSwift))
        assertTrue(snapshot.ownsFile(existingSwift))
        assertTrue(snapshot.checkoutRoots.contains(checkout))
        assertTrue(snapshot.warnings.any { "Missing" in it })

        val allTargetFiles = snapshot.projects.flatMap { it.targets }.flatMap { it.swiftFiles }
        assertTrue(allTargetFiles.contains(keep))
        assertTrue(allTargetFiles.contains(coreSwift))
        assertTrue(allTargetFiles.contains(existingSwift))
        assertFalse(allTargetFiles.contains(ignored))
        assertFalse(allTargetFiles.contains(unlisted))
    }

    @Test
    fun fallbackParserExtractsTargetsAndDependencies() {
        val source = """
            let package = Package(
                name: "Fallback",
                dependencies: [
                    .package(path: "../Shared"),
                    .package(url: "https://example.com/Lib.git", from: "1.0.0")
                ],
                targets: [
                    .target(name: "MainTarget"),
                    .testTarget(name: "MainTargetTests")
                ]
            )
        """.trimIndent()
        val parsed = SwiftPackageReader.parseFallback(source)
        assertFalse(parsed.fromDump)
        assertEquals(2, parsed.targets.size)
        assertEquals("MainTarget", parsed.targets[0].name)
        assertEquals("MainTargetTests", parsed.targets[1].name)
        assertEquals("test", parsed.targets[1].type)
        assertEquals(2, parsed.dependencies.size)
    }

    private fun write(file: Path, content: String): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, content).toRealPath()
    }
}
