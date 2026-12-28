package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KmpNameMapperTest {
    @Test
    fun computesKotlinFileFacadeNames() {
        assertEquals("UtilsKt", KmpNameMapper.facadeName("Utils.kt"))
        assertEquals("UtilsKt", KmpNameMapper.facadeName("utils.kt"))
        assertEquals("_123FileKt", KmpNameMapper.facadeName("123File.kt"))
        assertEquals("A_bKt", KmpNameMapper.facadeName("a\$b.kt"))
    }

    @Test
    fun stripsConfiguredKmpFrameworkPrefixes() {
        val names = KmpNameMapper.candidateKotlinNames("SharedUserRepo", listOf("Shared", "Kmp"))
        assertEquals(listOf("SharedUserRepo", "UserRepo"), names)
        assertEquals(listOf("Shared"), KmpNameMapper.candidateKotlinNames("Shared", listOf("Shared")))
    }

    @Test
    fun matchesSwiftCallLabelsIncludingDefaultsVarargsAndSuspendCompletion() {
        assertTrue(
            KmpNameMapper.acceptsCallLabels(
                listOf("name", "retries"),
                listOf(false, true),
                listOf(false, false),
                listOf("name")
            )
        )
        assertTrue(
            KmpNameMapper.acceptsCallLabels(
                listOf("items"),
                listOf(false),
                listOf(true),
                listOf("items", "_", "_")
            )
        )
        assertTrue(
            KmpNameMapper.acceptsCallLabels(
                listOf("id"),
                listOf(false),
                listOf(false),
                listOf("id", "completionHandler")
            )
        )
        assertFalse(
            KmpNameMapper.acceptsCallLabels(
                listOf("id"),
                listOf(false),
                listOf(false),
                listOf("wrong")
            )
        )
    }
}
