package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

class KmpBridgeNavigationTest {

    @Test
    fun rankAndFilterCinteropHitsPrefersImportedAppleWorkspaceOverIgnoredCopiesAndDerivedData() {
        val appleSource = "/Users/dev/KiftShowcase/Modules/KiftShowcaseCore/Sources/KiftShowcaseCoreShims/Factory.h"
        val depsCopy = "/Users/dev/KiftSample/dependencies/KiftShowcaseCoreShims/Factory.h"
        val nonIgnoredOther = "/Users/dev/OtherRepo/Sources/Factory.h"
        val derivedCopy = "/Users/dev/DerivedData/App/Build/Products/Debug-iphonesimulator/Factory.h"
        val objcImpl = "/Users/dev/KiftShowcase/Modules/KiftShowcaseCore/Sources/Factory.m"

        // 1. Imported Apple workspace real source vs VCS-ignored Gradle `dependencies/` copy (even in same Gradle root) -> keeps only Apple workspace source
        val appleVsDeps = KmpBridgeNavigation.rankAndFilterCinteropHits(listOf(depsCopy, appleSource)) { path ->
            when (path) {
                appleSource -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = false, inImportedWorkspace = true, vcsIgnored = false,
                    sameGradleRoot = false, objcImpl = false, path = path, offset = 10
                )
                else -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = false, inImportedWorkspace = false, vcsIgnored = true,
                    sameGradleRoot = true, objcImpl = false, path = path, offset = 10
                )
            }
        }
        assertEquals(listOf(appleSource), appleVsDeps)

        // 2. Imported Apple workspace source beats non-ignored non-workspace header
        val appleVsOther = KmpBridgeNavigation.rankAndFilterCinteropHits(listOf(nonIgnoredOther, appleSource)) { path ->
            when (path) {
                appleSource -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = false, inImportedWorkspace = true, vcsIgnored = false,
                    sameGradleRoot = false, objcImpl = false, path = path, offset = 10
                )
                else -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = false, inImportedWorkspace = false, vcsIgnored = false,
                    sameGradleRoot = true, objcImpl = false, path = path, offset = 10
                )
            }
        }
        assertEquals(listOf(appleSource), appleVsOther)

        // 3. When no Apple workspace is imported, VCS-ignored cinterop `dependencies/` copy wins over DerivedData fallback
        val depsVsDerived = KmpBridgeNavigation.rankAndFilterCinteropHits(listOf(derivedCopy, depsCopy)) { path ->
            when (path) {
                depsCopy -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = false, inImportedWorkspace = false, vcsIgnored = true,
                    sameGradleRoot = true, objcImpl = false, path = path, offset = 10
                )
                else -> KmpBridgeNavigation.CinteropCandidateRank(
                    generatedCopy = true, inImportedWorkspace = false, vcsIgnored = false,
                    sameGradleRoot = false, objcImpl = false, path = path, offset = 10
                )
            }
        }
        assertEquals(listOf(depsCopy), depsVsDerived)

        // 4. Only DerivedData fallback present -> kept
        val onlyDerived = KmpBridgeNavigation.rankAndFilterCinteropHits(listOf(derivedCopy)) { path ->
            KmpBridgeNavigation.CinteropCandidateRank(
                generatedCopy = true, inImportedWorkspace = false, vcsIgnored = false,
                sameGradleRoot = false, objcImpl = false, path = path, offset = 10
            )
        }
        assertEquals(listOf(derivedCopy), onlyDerived)

        // 5. Multiple real sources in the same tier -> all kept, ordered with header before ObjC implementation
        val multiReal = KmpBridgeNavigation.rankAndFilterCinteropHits(listOf(objcImpl, appleSource)) { path ->
            KmpBridgeNavigation.CinteropCandidateRank(
                generatedCopy = false, inImportedWorkspace = true, vcsIgnored = false,
                sameGradleRoot = false, objcImpl = path.endsWith(".m"), path = path, offset = 10
            )
        }
        assertEquals(listOf(appleSource, objcImpl), multiReal)
    }

    @Test
    fun filtersStaleLspLinesAndRecoversDriftedFacadeAndMemberDeclarations() {
        val tempRoot = Files.createTempDirectory("kmp-bridge-nav-test")
        try {
            val header = Files.createDirectories(tempRoot.resolve("launcher.framework/Headers")).resolve("launcher.h")
            val headerText = """
                #import <Foundation/Foundation.h>
                __attribute__((swift_name("KotlinBase")))
                @interface LauncherBase : NSObject
                @end
                __attribute__((swift_name("KotlinNumber")))
                @interface LauncherNumber : NSNumber
                @end
                @interface LauncherScrollKt : LauncherBase
                + (id)MppDemo_ScrollDraggingTest_7e259cc5ViewController __attribute__((swift_name("MppDemo_ScrollDraggingTest_7e259cc5ViewController()")));
                @end
                __attribute__((swift_name("HelloWorldKt")))
                @interface LauncherHelloWorldKt : LauncherBase
                + (id)OpacityOverlaySample0ViewController __attribute__((swift_name("OpacityOverlaySample0ViewController()")));
                + (id)TextParagraphWithSpanContentViewController __attribute__((swift_name("TextParagraphWithSpanContentViewController()")));
                + (id)TextSimpleViewController __attribute__((swift_name("TextSimpleViewController()")));
                @end
            """.trimIndent() + "\n"
            Files.writeString(header, headerText)

            val swiftCode = "HelloWorldKt.TextSimpleViewController()"
            val memberCtx = SourceScanner.extractSwiftContextAt(swiftCode, swiftCode.indexOf("TextSimpleViewController"))
            val ownerCtx = SourceScanner.extractSwiftContextAt(swiftCode, 0)

            val lines = headerText.lines()
            fun lineOf(needle: String): Int = lines.indexOfFirst { needle in it }
            fun locAt(line: Int) = com.bennyhuo.kift.lsp.SourceKitLspNavigation.LspTargetLocation(
                targetFile = null,
                targetPath = header,
                targetRange = null,
                zeroBasedLine = line,
                zeroBasedCol = 0,
                originSelectionRange = null
            )

            // Scenario 1: Clicking TextSimpleViewController returns fresh + drifted lines in launcher.h
            val memberTargets = KmpBridgeNavigation.resolveHeaderTargetsForLocations(
                lspLocations = listOf(
                    locAt(lineOf("TextSimpleViewController()")),
                    locAt(lineOf("TextParagraphWithSpanContentViewController()")),
                    locAt(lineOf("OpacityOverlaySample0ViewController()"))
                ),
                sourceWord = "TextSimpleViewController",
                swiftContext = memberCtx
            )
            assertEquals(1, memberTargets.size)
            assertEquals(KmpHeaderResolver.TargetKind.METHOD, memberTargets[0].first.kind)
            assertEquals("TextSimpleViewController", memberTargets[0].first.memberName)

            // Scenario 2: Clicking HelloWorldKt returns @interface, attribute line, and drifted function line
            val ownerTargets = KmpBridgeNavigation.resolveHeaderTargetsForLocations(
                lspLocations = listOf(
                    locAt(lineOf("@interface LauncherHelloWorldKt")),
                    locAt(lineOf("swift_name(\"HelloWorldKt\")")),
                    locAt(lineOf("MppDemo_ScrollDraggingTest_7e259cc5ViewController()"))
                ),
                sourceWord = "HelloWorldKt",
                swiftContext = ownerCtx
            )
            assertEquals(1, ownerTargets.size)
            assertEquals(KmpHeaderResolver.TargetKind.FILE_FACADE, ownerTargets[0].first.kind)
            assertEquals("HelloWorldKt", ownerTargets[0].first.ownerKotlinName)

            // Scenario 3: All LSP lines completely drifted -> falls back to scanning launcher.h cleanly
            val recoveredTargets = KmpBridgeNavigation.resolveHeaderTargetsForLocations(
                lspLocations = listOf(locAt(lineOf("MppDemo_ScrollDraggingTest_7e259cc5ViewController()"))),
                sourceWord = "HelloWorldKt",
                swiftContext = ownerCtx
            )
            assertEquals(1, recoveredTargets.size)
            assertEquals(KmpHeaderResolver.TargetKind.FILE_FACADE, recoveredTargets[0].first.kind)
            assertEquals("HelloWorldKt", recoveredTargets[0].first.ownerKotlinName)
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }
}
