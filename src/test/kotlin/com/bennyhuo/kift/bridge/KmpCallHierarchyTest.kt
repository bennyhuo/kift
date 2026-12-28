package com.bennyhuo.kift.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class KmpCallHierarchyTest {

    @Test
    fun groupsSwiftBridgeCallSitesByEnclosingCallableAndCountsDuplicates() {
        val swift = """
            struct RenderMetricsTestListView: View {
                private var demoEntries: [DemoEntry] {
                    [
                        DemoEntry(id: "first", makeViewController: { HelloWorldKt.TextSimpleViewController() }),
                        DemoEntry(id: "second", makeViewController: { HelloWorldKt.TextSimpleViewController() })
                    ]
                }

                func buildPreview() {
                    HelloWorldKt.TextSimpleViewController()
                }
            }
        """.trimIndent() + "\n"

        val firstCallOffset = swift.indexOf("TextSimpleViewController")
        val secondCallOffset = swift.indexOf("TextSimpleViewController", firstCallOffset + 1)
        val thirdCallOffset = swift.lastIndexOf("TextSimpleViewController")

        val grouped = KmpCallHierarchyProvider.groupAppleCallSites(
            listOf(
                KmpCallHierarchyProvider.AppleCallSiteInput(
                    payload = "RenderMetricsTestListView.swift",
                    filePath = "/Example/KiftShowcaseApp/RenderMetricsTestListView.swift",
                    fileName = "RenderMetricsTestListView.swift",
                    content = swift,
                    isSwift = true,
                    callOffset = secondCallOffset,
                    fallbackLineOneBased = 5
                ),
                KmpCallHierarchyProvider.AppleCallSiteInput(
                    payload = "RenderMetricsTestListView.swift",
                    filePath = "/Example/KiftShowcaseApp/RenderMetricsTestListView.swift",
                    fileName = "RenderMetricsTestListView.swift",
                    content = swift,
                    isSwift = true,
                    callOffset = firstCallOffset,
                    fallbackLineOneBased = 4
                ),
                KmpCallHierarchyProvider.AppleCallSiteInput(
                    payload = "RenderMetricsTestListView.swift",
                    filePath = "/Example/KiftShowcaseApp/RenderMetricsTestListView.swift",
                    fileName = "RenderMetricsTestListView.swift",
                    content = swift,
                    isSwift = true,
                    callOffset = thirdCallOffset,
                    fallbackLineOneBased = 10
                )
            )
        )

        assertEquals(2, grouped.size)

        assertEquals("RenderMetricsTestListView.demoEntries", grouped[0].displayName)
        assertEquals(firstCallOffset, grouped[0].firstCallOffset)
        assertEquals(swift.indexOf("demoEntries: [DemoEntry]"), grouped[0].declOffset)
        assertEquals(2, grouped[0].usageCount)

        assertEquals("RenderMetricsTestListView.buildPreview()", grouped[1].displayName)
        assertEquals(thirdCallOffset, grouped[1].firstCallOffset)
        assertEquals(swift.indexOf("buildPreview()"), grouped[1].declOffset)
        assertEquals(1, grouped[1].usageCount)
    }
}
