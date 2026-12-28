package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path

class XcodeTestRunnerTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun parsesClassicXctestPassFailSkipAndAssertionLocations() {
        val messages = mutableListOf<String>()
        val parser = XcodeTestOutputParser { messages.add(it) }

        val lines = listOf(
            "Test Suite 'All tests' started at 2026-12-24 18:00:00.000.",
            "Test Suite 'DemoTests.xctest' started at 2026-12-24 18:00:00.001.",
            "Test Suite 'GreetingTests' started at 2026-12-24 18:00:00.002.",
            "Test Case '-[DemoTests.GreetingTests testPasses]' started.",
            "some test print line",
            "Test Case '-[DemoTests.GreetingTests testPasses]' passed (0.015 seconds).",
            "Test Case '-[DemoTests.GreetingTests testFails]' started.",
            "/tmp/DemoTests/GreetingTests.swift:42: error: -[DemoTests.GreetingTests testFails] : XCTAssertEqual failed: (\"1\") is not equal to (\"2\")",
            "Test Case '-[DemoTests.GreetingTests testFails]' failed (0.042 seconds).",
            "Test Case '-[DemoTests.GreetingTests testSkipped]' started.",
            "Test Case '-[DemoTests.GreetingTests testSkipped]' skipped (0.001 seconds).",
            "Test Suite 'GreetingTests' failed at 2026-12-24 18:00:00.100.",
            "Test Suite 'DemoTests.xctest' failed at 2026-12-24 18:00:00.101.",
            "Test Suite 'All tests' failed at 2026-12-24 18:00:00.102."
        )
        lines.forEach(parser::acceptLine)
        parser.finish()

        assertEquals(1, parser.passedCount)
        assertEquals(1, parser.failedCount)
        assertEquals(1, parser.skippedCount)

        val joined = messages.joinToString("")
        assertTrue(joined.contains("testSuiteStarted name='GreetingTests'"))
        assertTrue(joined.contains("testStarted name='testPasses' locationHint='kift-xctest://GreetingTests/testPasses'"))
        assertTrue(joined.contains("testStdOut name='testPasses'"))
        assertTrue(joined.contains("testFinished name='testPasses' duration='15'"))
        assertTrue(joined.contains("testFailed name='testFails'"))
        assertTrue(joined.contains("XCTAssertEqual failed"))
        assertTrue(joined.contains("/tmp/DemoTests/GreetingTests.swift:42"))
        assertTrue(joined.contains("testIgnored name='testSkipped'"))
        assertTrue(joined.contains("testSuiteFinished name='GreetingTests'"))
    }

    @Test
    fun parsesSwiftTestingOutputAndClosesDanglingTestsOnFinish() {
        val messages = mutableListOf<String>()
        val parser = XcodeTestOutputParser { messages.add(it) }

        parser.acceptLine("◇ Test \"greetingWorks()\" started.")
        parser.acceptLine("✔ Test \"greetingWorks()\" passed after 0.004 seconds.")
        parser.acceptLine("◇ Test \"brokenCase()\" started.")
        parser.acceptLine("✘ Test \"brokenCase()\" recorded an issue at DemoTests.swift:19: Expectation failed")
        parser.acceptLine("✘ Test \"brokenCase()\" failed after 0.009 seconds.")
        parser.finish()

        assertEquals(1, parser.passedCount)
        assertEquals(1, parser.failedCount)
        val joined = messages.joinToString("")
        assertTrue(joined.contains("testStarted name='greetingWorks()'"))
        assertTrue(joined.contains("testFinished name='greetingWorks()' duration='4'"))
        assertTrue(joined.contains("testFailed name='brokenCase()'"))
        assertTrue(joined.contains("Expectation failed"))
    }

    @Test
    fun buildsXcodeTestCommandArgsAndParsesSpecifiers() {
        val specifiers = XcodeTestRunProfileState.parseTestSpecifiers("DemoTests/LoginTests, DemoTests/CartTests/testTotal\n")
        assertEquals(listOf("DemoTests/LoginTests", "DemoTests/CartTests/testTotal"), specifiers)

        val args = XcodeTestRunProfileState.buildXcodeTestArgs(
            entry = Path.of("/tmp/App.xcworkspace"),
            scheme = "AppTests",
            configuration = "Debug",
            destinationUdid = "SIM-123",
            onlyTesting = listOf("DemoTests/LoginTests"),
            skipTesting = listOf("DemoTests/SlowTests"),
            extraArgs = listOf("-enableCodeCoverage", "YES"),
            testPlan = "SmokePlan"
        )
        assertEquals(
            listOf(
                "-workspace", "/tmp/App.xcworkspace",
                "-scheme", "AppTests",
                "-testPlan", "SmokePlan",
                "-configuration", "Debug",
                "-destination", "id=SIM-123",
                "-only-testing:DemoTests/LoginTests",
                "-skip-testing:DemoTests/SlowTests",
                "-enableCodeCoverage", "YES",
                "test"
            ),
            args
        )
    }

    @Test
    fun discoversTestableSchemesIgnoringSkippedTestables() {
        val dir = temp.root.toPath()
        val enabledScheme = dir.resolve("DemoApp.xcscheme")
        Files.writeString(
            enabledScheme,
            """
            <Scheme version="1.7">
              <TestAction buildConfiguration="Debug">
                <Testables>
                  <TestableReference skipped="NO">
                    <BuildableReference BuildableName="DemoAppTests.xctest" BlueprintName="DemoAppTests"/>
                  </TestableReference>
                </Testables>
              </TestAction>
            </Scheme>
            """.trimIndent()
        )
        val parsed = XcodeSchemeReader.parseTestableSchemeFile(enabledScheme)
        assertNotNull(parsed)
        assertEquals("DemoApp", parsed!!.name)
        assertEquals("DemoAppTests", parsed.blueprintName)

        val skippedScheme = dir.resolve("SkippedOnly.xcscheme")
        Files.writeString(
            skippedScheme,
            """
            <Scheme version="1.7">
              <TestAction buildConfiguration="Debug">
                <Testables>
                  <TestableReference skipped="YES">
                    <BuildableReference BuildableName="DisabledTests.xctest" BlueprintName="DisabledTests"/>
                  </TestableReference>
                </Testables>
              </TestAction>
            </Scheme>
            """.trimIndent()
        )
        assertNull(XcodeSchemeReader.parseTestableSchemeFile(skippedScheme))

        val testPlanOnlyScheme = dir.resolve("ConsistencyTests.xcscheme")
        Files.writeString(
            testPlanOnlyScheme,
            """
            <Scheme version="1.7">
              <TestAction buildConfiguration="Debug">
                <TestPlans>
                  <TestPlanReference reference="container:../Tests/PlanA.xctestplan"/>
                  <TestPlanReference reference="container:../Tests/PlanB.xctestplan" default="YES"/>
                </TestPlans>
              </TestAction>
            </Scheme>
            """.trimIndent()
        )
        val parsedPlan = XcodeSchemeReader.parseTestableSchemeFile(testPlanOnlyScheme)
        assertNotNull(parsedPlan)
        assertEquals("ConsistencyTests", parsedPlan!!.name)
        assertEquals(listOf("PlanA", "PlanB"), parsedPlan.testPlans)
        assertEquals("PlanB", parsedPlan.defaultTestPlan)
    }
}
