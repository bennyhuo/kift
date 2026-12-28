package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Test

class XcodeTestLineMarkerTest {
    @Test
    fun detectsSwiftXcTestAndSwiftTestingDeclarations() {
        val swiftSource = """
            import XCTest
            import Testing

            final class LoginViewModelTests: XCTestCase {
                func helperNotATest() {}

                func testValidCredentials() {
                    XCTAssertTrue(true)
                }

                @MainActor
                func testLogoutClearsSession() async throws {}
            }

            @Suite("Cart Suite")
            struct CartTests {
                @Test
                func addsItems() {}
            }
        """.trimIndent()

        val detected = XcodeTestSourceDetector.detectTestDeclarations(swiftSource, isObjC = false)
        assertEquals(
            listOf(
                "AppTests/LoginViewModelTests",
                "AppTests/LoginViewModelTests/testValidCredentials",
                "AppTests/LoginViewModelTests/testLogoutClearsSession",
                "AppTests/CartTests",
                "AppTests/CartTests/addsItems"
            ),
            detected.map { it.toOnlyTestingSpecifier("AppTests") }
        )
    }

    @Test
    fun detectsObjectiveCXcTestDeclarations() {
        val objcSource = """
            @interface RenderBridgeTests : XCTestCase
            @end

            @implementation RenderBridgeTests
            - (void)helperMethod {}
            - (void)testMetalLayerCreation {
            }
            @end
        """.trimIndent()

        val detected = XcodeTestSourceDetector.detectTestDeclarations(objcSource, isObjC = true)
        assertEquals(
            listOf(
                "RenderTests/RenderBridgeTests",
                "RenderTests/RenderBridgeTests/testMetalLayerCreation"
            ),
            detected.map { it.toOnlyTestingSpecifier("RenderTests") }
        )
    }
}
