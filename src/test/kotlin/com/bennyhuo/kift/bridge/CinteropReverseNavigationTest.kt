package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinteropReverseNavigationTest {
    @Test
    fun buildsCandidateOwnerClassNamesForProtocolsAndClasses() {
        assertEquals(
            listOf("DemoViewProtocol", "DemoViewProtocolMeta", "DemoView"),
            CinteropReverseNavigation.candidateOwnerClassNames("DemoView", SourceScanner.ObjCKind.PROTOCOL, includeMeta = true)
        )
        assertEquals(
            listOf("DemoViewProtocol", "DemoView"),
            CinteropReverseNavigation.candidateOwnerClassNames("DemoView", SourceScanner.ObjCKind.PROTOCOL, includeMeta = false)
        )
        assertEquals(
            listOf("DemoHost", "DemoHostMeta"),
            CinteropReverseNavigation.candidateOwnerClassNames("DemoHost", SourceScanner.ObjCKind.CLASS, includeMeta = true)
        )
        assertEquals(
            listOf("DemoHost"),
            CinteropReverseNavigation.candidateOwnerClassNames("DemoHost", SourceScanner.ObjCKind.CLASS, includeMeta = false)
        )
    }

    @Test
    fun matchesCinteropPropertyMembersIncludingAccessorsAndBooleanPrefixes() {
        val rwProp = SourceScanner.ObjCHeaderDeclAtCaret(
            kind = SourceScanner.ObjCHeaderDeclKind.OBJC_PROPERTY,
            name = "hostId",
            ownerName = "DemoView",
            ownerKind = SourceScanner.ObjCKind.PROTOCOL,
            objcSelector = "hostId",
            setterSelector = "setHostId:"
        )
        assertTrue(CinteropReverseNavigation.matchesCinteropPropertyMember(true, "hostId", "hostId", "setHostId:", rwProp))
        assertTrue(CinteropReverseNavigation.matchesCinteropPropertyMember(false, "hostId", "hostId", null, rwProp))
        assertTrue(CinteropReverseNavigation.matchesCinteropPropertyMember(false, "setHostId", "setHostId:", null, rwProp))
        assertFalse(CinteropReverseNavigation.matchesCinteropPropertyMember(true, "sceneId", "sceneId", "setSceneId:", rwProp))

        val boolProp = SourceScanner.ObjCHeaderDeclAtCaret(
            kind = SourceScanner.ObjCHeaderDeclKind.OBJC_PROPERTY,
            name = "enabled",
            ownerName = "DemoView",
            ownerKind = SourceScanner.ObjCKind.PROTOCOL,
            objcSelector = "isEnabled",
            setterSelector = null
        )
        assertTrue(CinteropReverseNavigation.matchesCinteropPropertyMember(true, "isEnabled", "isEnabled", null, boolProp))
        assertTrue(CinteropReverseNavigation.matchesCinteropPropertyMember(true, "enabled", null, null, boolProp))
        assertFalse(CinteropReverseNavigation.matchesCinteropPropertyMember(false, "setEnabled", "setEnabled:", null, boolProp))
    }

    @Test
    fun matchesCinteropMethodsByExactSelectorAndHandlesOverloads() {
        val method = SourceScanner.ObjCHeaderDeclAtCaret(
            kind = SourceScanner.ObjCHeaderDeclKind.OBJC_METHOD,
            name = "scheduleFrameWithRequestId",
            ownerName = "DemoDelegate",
            ownerKind = SourceScanner.ObjCKind.PROTOCOL,
            objcSelector = "scheduleFrameWithRequestId:generation:frame:reject:"
        )
        assertTrue(
            CinteropReverseNavigation.matchesCinteropMethodMember(
                "scheduleFrameWithRequestId",
                "scheduleFrameWithRequestId:generation:frame:reject:",
                method
            )
        )
        assertFalse(
            CinteropReverseNavigation.matchesCinteropMethodMember(
                "scheduleFrameWithRequestId",
                "scheduleFrameWithRequestId:generation:frame:enqueued:started:rejectWithReason:",
                method
            )
        )
        assertTrue(
            CinteropReverseNavigation.matchesCinteropMethodMember(
                "scheduleFrameWithRequestId",
                null,
                method
            )
        )
    }

    @Test
    fun matchesExtensionReceiversWithNullabilityAndPackageQualification() {
        assertTrue(CinteropReverseNavigation.matchesExtensionReceiver("DemoHost", "DemoHost", SourceScanner.ObjCKind.CLASS))
        assertTrue(CinteropReverseNavigation.matchesExtensionReceiver("platform.UIKit.DemoHost?", "DemoHost", SourceScanner.ObjCKind.CLASS))
        assertTrue(CinteropReverseNavigation.matchesExtensionReceiver("DemoViewProtocol", "DemoView", SourceScanner.ObjCKind.PROTOCOL))
        assertFalse(CinteropReverseNavigation.matchesExtensionReceiver("OtherHost", "DemoHost", SourceScanner.ObjCKind.CLASS))
    }
}
