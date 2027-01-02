package com.bennyhuo.kift.lsp

import com.intellij.openapi.util.TextRange
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier

class SourceKitLspNavigationTest {

    @Test
    fun identifierRangeAtHandlesIdentifiersTrailingCaretNumbersAndNull() {
        val code = "let value_1 = \$0 + 1234"
        // "value_1" is at [4, 11)
        assertEquals(TextRange.create(4, 11), SourceKitLspNavigation.identifierRangeAt(code, 4, false))
        assertEquals(TextRange.create(4, 11), SourceKitLspNavigation.identifierRangeAt(code, 7, false))
        assertEquals(TextRange.create(4, 11), SourceKitLspNavigation.identifierRangeAt(code, 10, false))
        // Trailing space at 11: rejected for hover, accepted when trailing caret is allowed
        assertNull(SourceKitLspNavigation.identifierRangeAt(code, 11, false))
        assertEquals(TextRange.create(4, 11), SourceKitLspNavigation.identifierRangeAt(code, 11, true))
        // "$0" is valid closure shorthand identifier
        assertEquals(TextRange.create(14, 16), SourceKitLspNavigation.identifierRangeAt(code, 14, false))
        // "1234" starts with a digit -> rejected
        assertNull(SourceKitLspNavigation.identifierRangeAt(code, 20, false))
        assertNull(SourceKitLspNavigation.identifierRangeAt(code, code.length, true))
        // Edge cases
        assertNull(SourceKitLspNavigation.identifierRangeAt(null, 0, false))
        assertNull(SourceKitLspNavigation.identifierRangeAt("", 0, true))
        assertNull(SourceKitLspNavigation.identifierRangeAt(code, -1, false))
        assertNull(SourceKitLspNavigation.identifierRangeAt(code, code.length + 1, false))
    }

    @Test
    fun isNonNavigableKeywordFiltersStructuralKeywordsOnly() {
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("let"))
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("func"))
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("if"))
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("return"))
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("typedef"))
        assertTrue(SourceKitLspNavigation.isNonNavigableKeyword("NO"))

        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("self"))
        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("Self"))
        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("super"))
        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("init"))
        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("String"))
        assertFalse(SourceKitLspNavigation.isNonNavigableKeyword("View"))
    }

    @Test
    fun extractDeclarationSummaryNormalizesStripsAndTruncates() {
        val text = """
            public final class   BaseGreeter:   Greeter {
                @interface   MyObjCView  :  UIView  ;

                public func veryLongFunctionSignatureWithManyParametersAndGenericsThatMustDefinitelyBeTruncatedBeforeExceedingLimit<T: Sendable>(first: Int, second: String) -> Bool {
        """.trimIndent() + "\n"
        assertEquals(
            "public final class BaseGreeter: Greeter",
            SourceKitLspNavigation.extractDeclarationSummary(text, 0, "fallback")
        )
        assertEquals(
            "@interface MyObjCView : UIView",
            SourceKitLspNavigation.extractDeclarationSummary(text, 1, "fallback")
        )
        assertEquals("fallback", SourceKitLspNavigation.extractDeclarationSummary(text, 2, "fallback"))
        val truncated = SourceKitLspNavigation.extractDeclarationSummary(text, 3, "fallback")
        assertTrue("Expected <= 80 chars, got ${truncated.length}", truncated.length <= 80)
        assertTrue(truncated.endsWith("…"))
        assertEquals("fallback", SourceKitLspNavigation.extractDeclarationSummary(text, 99, "fallback"))
        assertEquals("fallback", SourceKitLspNavigation.extractDeclarationSummary(null as CharSequence?, 0, "fallback"))
    }

    @Test
    fun ttlCacheSupportsExpiryLruEvictionAndModStampKeys() {
        val now = AtomicLong(1000L)
        val cache = SourceKitLspNavigation.TtlCache<SourceKitLspNavigation.CacheKey, String>(
            2, 5000L, 800L, LongSupplier { now.get() }
        )
        val k1 = SourceKitLspNavigation.CacheKey("/a.swift", 1L, 0, 5)
        val k2 = SourceKitLspNavigation.CacheKey("/a.swift", 2L, 0, 5)
        val k3 = SourceKitLspNavigation.CacheKey("/b.swift", 1L, 0, 5)
        val kEmpty = SourceKitLspNavigation.CacheKey("/c.swift", 1L, 0, 5)

        cache.put(k1, "res1", false)
        cache.put(k2, "res2", false)
        assertEquals("res1", cache.get(k1)) // Touch k1 so k2 is LRU
        cache.put(k3, "res3", false)
        assertEquals(2, cache.size())
        assertNull("LRU entry k2 should be evicted", cache.get(k2))
        assertEquals("res1", cache.get(k1))
        assertEquals("res3", cache.get(k3))

        // Non-empty TTL expiry
        now.set(6001L)
        assertNull(cache.get(k1))

        // Shorter empty TTL
        now.set(10000L)
        cache.put(kEmpty, "", true)
        now.set(10500L)
        assertEquals("", cache.get(kEmpty))
        now.set(10900L)
        assertNull("Empty cache entry should expire after emptyTtlMs", cache.get(kEmpty))
    }

    @Test
    fun isSelfLocationDistinguishesSelfDeclarationFromOtherLinesAndFiles() {
        val swift = "protocol Greeter {\n}\nfunc f(g: Greeter) {}\n"
        val current = Path.of("/tmp/Demo.swift")
        val other = Path.of("/tmp/Other.swift")

        // Line 0 "Greeter" is at [9, 16)
        val declRange = TextRange.create(9, 16)
        val callRange = TextRange.create(29, 36)
        val declTarget = SourceKitLspNavigation.LspTargetLocation(null, current, null, 0, 9, null)
        val otherFileTarget = SourceKitLspNavigation.LspTargetLocation(null, other, null, 0, 9, null)

        assertTrue(SourceKitLspNavigation.isSelfLocation(current.toString(), swift, declRange, declTarget))
        assertFalse(SourceKitLspNavigation.isSelfLocation(current.toString(), swift, callRange, declTarget))
        assertFalse(SourceKitLspNavigation.isSelfLocation(current.toString(), swift, declRange, otherFileTarget))
    }

    @Test
    fun preferRealSourceLocationsDropsBuildArtifactCopiesWhenRealSourceExists() {
        val realA = Path.of("/Users/dev/Modules/KiftShowcaseCore/Sources/KiftShowcaseCoreShims/KiftShowcaseCoreRenderEffect.h")
        val realB = Path.of("/Users/dev/Modules/KiftShowcaseCore/Sources/Other.swift")
        val derived = Path.of("/Users/dev/Library/Developer/Xcode/DerivedData/App-abc/Build/Products/Debug-iphonesimulator/KiftShowcaseCore/KiftShowcaseCore.framework/Headers/KiftShowcaseCoreRenderEffect.h")
        val podsHeader = Path.of("/Users/dev/Example/Pods/Headers/Public/KiftShowcaseCore/KiftShowcaseCoreRenderEffect.h")
        val dotBuild = Path.of("/Users/dev/.build/checkouts/Pkg/Sources/Foo.swift")

        fun loc(p: Path) = SourceKitLspNavigation.LspTargetLocation(null, p, null, 2, 0, null)

        val locRealA = loc(realA)
        val locRealB = loc(realB)
        val locDerived = loc(derived)
        val locPods = loc(podsHeader)
        val locDotBuild = loc(dotBuild)

        // DerivedData copy + real source -> only real source remains
        assertEquals(
            listOf(locRealA),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(locDerived, locRealA))
        )
        // Pods/Headers and .build copies + real source -> only real source remains
        assertEquals(
            listOf(locRealA),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(locPods, locDotBuild, locRealA))
        )
        // Single DerivedData copy -> kept as fallback
        assertEquals(
            listOf(locDerived),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(locDerived))
        )
        // Multiple build-artifact copies with no real source -> all kept as fallback
        assertEquals(
            listOf(locDerived, locPods),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(locDerived, locPods))
        )
        // Multiple real sources -> all kept
        assertEquals(
            listOf(locRealA, locRealB),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(locRealA, locRealB))
        )
    }

    @Test
    fun preferRealSourceLocationsDeduplicatesPlatformSdksPreferringIphoneOs() {
        val iosRoot = "/Applications/Xcode.app/Contents/Developer/Platforms/iPhoneOS.platform/Developer/SDKs/iPhoneOS27.0.sdk"
        val simRoot = "/Applications/Xcode.app/Contents/Developer/Platforms/iPhoneSimulator.platform/Developer/SDKs/iPhoneSimulator27.0.sdk"

        fun loc(p: String, line: Int) =
            SourceKitLspNavigation.LspTargetLocation(null, Path.of(p), null, line, 0, null)

        val shadowSim = loc("$simRoot/System/Library/Frameworks/UIKit.framework/Headers/NSShadow.h", 14)
        val shadowIos = loc("$iosRoot/System/Library/Frameworks/UIKit.framework/Headers/NSShadow.h", 14)

        // 1. NSShadow on Simulator + iPhoneOS (same line) -> keeps only iPhoneOS
        assertEquals(
            listOf(shadowIos),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(shadowSim, shadowIos))
        )

        // 2. MTLDevice on Simulator vs iPhoneOS (different lines due to simulator-stripped APIs) -> keeps only iPhoneOS
        val mtlSim = loc("$simRoot/System/Library/Frameworks/Metal.framework/Headers/MTLDevice.h", 140)
        val mtlIos = loc("$iosRoot/System/Library/Frameworks/Metal.framework/Headers/MTLDevice.h", 180)
        assertEquals(
            listOf(mtlIos),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(mtlSim, mtlIos))
        )

        // 3. Multiple declarations in winning iPhoneOS header + one in Simulator -> preserves all iPhoneOS entries
        val mtlIos2 = loc("$iosRoot/System/Library/Frameworks/Metal.framework/Headers/MTLDevice.h", 210)
        assertEquals(
            listOf(mtlIos, mtlIos2),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(mtlIos, mtlSim, mtlIos2))
        )

        // 4. Single Simulator location -> kept unchanged
        assertEquals(
            listOf(shadowSim),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(shadowSim))
        )

        // 5. Different SDK-relative paths across platforms -> both kept
        assertEquals(
            listOf(shadowIos, mtlSim),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(shadowIos, mtlSim))
        )

        // 6. Non-SDK source alongside duplicate SDK headers -> keeps non-SDK source and winning iPhoneOS header
        val localImpl = loc("/Users/dev/App/MyShadow.m", 5)
        assertEquals(
            listOf(localImpl, shadowIos),
            SourceKitLspNavigation.preferRealSourceLocations(listOf(shadowSim, localImpl, shadowIos))
        )
    }

    @Test
    fun resolveUsageRangeExpandsZeroWidthLspReferenceRangesToIdentifier() {
        val swift = """
            func useFeature() -> Any {
                return FeatureRegistry<SafeMapKey>.sortedSetSafeMap
            }
        """.trimIndent() + "\n"
        val startCol = swift.lines()[1].indexOf("sortedSetSafeMap")
        val zeroWidthRange = Range(Position(1, startCol), Position(1, startCol))
        val resolvedZeroWidth = SourceKitLspNavigation.resolveUsageRange(swift, zeroWidthRange, 1, startCol)
        assertEquals("sortedSetSafeMap", resolvedZeroWidth.substring(swift))

        val explicitRange = Range(Position(1, startCol), Position(1, startCol + 6))
        val resolvedExplicit = SourceKitLspNavigation.resolveUsageRange(swift, explicitRange, 1, startCol)
        assertEquals("sorted", resolvedExplicit.substring(swift))

        val nonIdentifierRange = Range(Position(0, 0), Position(0, 0))
        val resolvedPunct = SourceKitLspNavigation.resolveUsageRange("()", nonIdentifierRange, 0, 0)
        assertEquals("(", resolvedPunct.substring("()"))

        assertEquals(TextRange.EMPTY_RANGE, SourceKitLspNavigation.resolveUsageRange("", null, 0, 0))
    }
}
