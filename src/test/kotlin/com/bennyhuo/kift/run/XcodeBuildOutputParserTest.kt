package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Path

class XcodeBuildOutputParserTest {

    private sealed class Event {
        data class Start(val id: String, val parentId: String, val title: String) : Event()
        data class Finish(val id: String, val title: String, val success: Boolean) : Event()
        data class FileMsg(
            val parentId: String,
            val kind: XcodeBuildOutputParser.DiagnosticKind,
            val group: String,
            val message: String,
            val file: Path,
            val line0: Int,
            val col0: Int
        ) : Event()

        data class Msg(
            val parentId: String,
            val kind: XcodeBuildOutputParser.DiagnosticKind,
            val group: String,
            val message: String
        ) : Event()
    }

    private fun newRecordingParser(): Pair<XcodeBuildOutputParser, MutableList<Event>> {
        val events = mutableListOf<Event>()
        val parser = XcodeBuildOutputParser(object : XcodeBuildOutputParser.EventSink {
            override fun onStartNode(nodeId: String, parentId: String, title: String) {
                events.add(Event.Start(nodeId, parentId, title))
            }

            override fun onFinishNode(nodeId: String, title: String, success: Boolean) {
                events.add(Event.Finish(nodeId, title, success))
            }

            override fun onFileMessage(
                parentId: String,
                kind: XcodeBuildOutputParser.DiagnosticKind,
                group: String,
                message: String,
                detail: String,
                file: Path,
                lineZeroBased: Int,
                columnZeroBased: Int
            ) {
                events.add(Event.FileMsg(parentId, kind, group, message, file, lineZeroBased, columnZeroBased))
            }

            override fun onMessage(
                parentId: String,
                kind: XcodeBuildOutputParser.DiagnosticKind,
                group: String,
                message: String,
                detail: String
            ) {
                events.add(Event.Msg(parentId, kind, group, message))
            }

            override fun onOutput(parentId: String, text: String, isStderr: Boolean) = Unit
        })
        return parser to events
    }

    @Test
    fun groupsPhasesTargetsScriptsAndDeduplicatesCompilerDiagnostics() {
        val (parser, events) = newRecordingParser()
        val lines = listOf(
            "Prepare packages",
            "ComputeTargetDependencyGraph",
            "PhaseScriptExecution [CP-User]\\ Build\\ KMP /tmp/build.sh (in target 'Pods-KiftShowcaseApp' from project 'Pods')",
            "> Task :shared:syncFramework FAILED",
            "e: file:///Users/dev/KMP/Shared.kt:12:5 Unresolved reference 'foo'",
            "CompileSwift normal arm64 /Users/dev/App/ViewController.swift (in target 'KiftShowcaseApp' from project 'KiftShowcaseApp')",
            "/Users/dev/App/ViewController.swift:42:13: warning: 'openURL' is deprecated [-Wdeprecated-declarations]",
            "/Users/dev/App/ViewController.swift:42:13: warning: 'openURL' is deprecated [-Wdeprecated-declarations]",
            "/Users/dev/App/ViewController.swift:42:13: note: candidate declared here",
            "/Users/dev/App/ViewController.swift:50:9: error: cannot find 'bar' in scope",
            "ld: error: undefined symbol: _missing_sym",
            "** BUILD FAILED **"
        )

        lines.forEach { parser.acceptLine(it, false) }
        parser.finish(succeeded = false)

        assertEquals(4, parser.errorCount)
        assertEquals(1, parser.warningCount)
        assertTrue(parser.hasFailures)
        assertEquals(2, events.filterIsInstance<Event.Msg>().size)

        val starts = events.filterIsInstance<Event.Start>()
        assertEquals(
            listOf(
                Event.Start("phase:prepare", "root", "Prepare build"),
                Event.Start("target:Pods:Pods-KiftShowcaseApp", "root", "Target 'Pods-KiftShowcaseApp' (Pods)"),
                Event.Start("script:target:Pods:Pods-KiftShowcaseApp:1", "target:Pods:Pods-KiftShowcaseApp", "Script: [CP-User] Build KMP"),
                Event.Start("target:KiftShowcaseApp:KiftShowcaseApp", "root", "Target 'KiftShowcaseApp' (KiftShowcaseApp)")
            ),
            starts
        )

        val fileMsgs = events.filterIsInstance<Event.FileMsg>()
        assertEquals(3, fileMsgs.size)
        assertEquals(
            Event.FileMsg(
                "script:target:Pods:Pods-KiftShowcaseApp:1",
                XcodeBuildOutputParser.DiagnosticKind.ERROR,
                "Kotlin Compiler",
                "Unresolved reference 'foo'",
                Path.of("/Users/dev/KMP/Shared.kt"),
                11,
                4
            ),
            fileMsgs[0]
        )
        assertEquals(
            Event.FileMsg(
                "target:KiftShowcaseApp:KiftShowcaseApp",
                XcodeBuildOutputParser.DiagnosticKind.WARNING,
                "Compiler",
                "'openURL' is deprecated [-Wdeprecated-declarations]",
                Path.of("/Users/dev/App/ViewController.swift"),
                41,
                12
            ),
            fileMsgs[1]
        )
        assertEquals(
            Event.FileMsg(
                "target:KiftShowcaseApp:KiftShowcaseApp",
                XcodeBuildOutputParser.DiagnosticKind.ERROR,
                "Compiler",
                "cannot find 'bar' in scope",
                Path.of("/Users/dev/App/ViewController.swift"),
                49,
                8
            ),
            fileMsgs[2]
        )

        val finishes = events.filterIsInstance<Event.Finish>().associateBy { it.id }
        assertFalse(finishes["target:Pods:Pods-KiftShowcaseApp"]!!.success)
        assertFalse(finishes["target:KiftShowcaseApp:KiftShowcaseApp"]!!.success)
    }

    @Test
    fun parsesXcodeprojWarningsAndMarksCleanSuccess() {
        val (parser, events) = newRecordingParser()
        parser.acceptLine("ComputeTargetDependencyGraph")
        parser.acceptLine("CompileC /tmp/Foo.o /Users/dev/Foo.m (in target 'App' from project 'App')")
        parser.acceptLine("/Users/dev/App.xcodeproj: warning: Update to recommended settings")
        parser.acceptLine("** BUILD SUCCEEDED **")
        parser.finish(succeeded = true)

        assertEquals(0, parser.errorCount)
        assertEquals(1, parser.warningCount)
        assertFalse(parser.hasFailures)

        val finishes = events.filterIsInstance<Event.Finish>()
        assertTrue(finishes.all { it.success })
        assertEquals(1, events.filterIsInstance<Event.FileMsg>().size)
    }

    @Test
    fun emitsGradleTaskSummaryInfoForCleanScriptPhase() {
        val (parser, events) = newRecordingParser()
        val lines = listOf(
            "PhaseScriptExecution [CP-User]\\ [Hermetic]\\ Build\\ KiftShowcaseKMP /tmp/build.sh (in target 'KiftShowcaseKMP' from project 'Pods')",
            "> Task :business:launcher:launcher:compileKotlinIosSimulatorArm64 UP-TO-DATE",
            "> Task :business:launcher:launcher:syncFramework",
            "CompileSwift normal arm64 /Users/dev/App/ViewController.swift (in target 'KiftShowcaseApp' from project 'KiftShowcaseApp')",
            "** BUILD SUCCEEDED **"
        )

        lines.forEach { parser.acceptLine(it, false) }
        parser.finish(succeeded = true)

        assertEquals(0, parser.errorCount)
        assertEquals(0, parser.warningCount)
        assertFalse(parser.hasFailures)

        val infos = events.filterIsInstance<Event.Msg>().filter { it.kind == XcodeBuildOutputParser.DiagnosticKind.INFO }
        assertEquals(1, infos.size)
        assertEquals("script:target:Pods:KiftShowcaseKMP:1", infos.first().parentId)
        assertEquals("Gradle", infos.first().group)
        assertTrue(infos.first().message.contains("2 task(s)"))
        assertTrue(infos.first().message.contains(":business:launcher:launcher:syncFramework"))
    }

    @Test
    fun mirrorsScriptAndTargetOutputsToRootAndAncestorNodesWithoutDuplicates() {
        val buildId = "BUILD_ROOT"
        val nodeParents = mapOf<String, Any>(
            "target:Pods:KiftShowcaseKMP" to buildId,
            "script:target:Pods:KiftShowcaseKMP:1" to "target:Pods:KiftShowcaseKMP"
        )

        assertEquals(
            listOf<Any>(buildId),
            XcodeBuildReporter.resolveOutputTargets(XcodeBuildOutputParser.DEFAULT_ROOT_ID, buildId, nodeParents)
        )
        assertEquals(
            listOf<Any>(buildId, "target:Pods:KiftShowcaseKMP"),
            XcodeBuildReporter.resolveOutputTargets("target:Pods:KiftShowcaseKMP", buildId, nodeParents)
        )
        assertEquals(
            listOf<Any>(buildId, "script:target:Pods:KiftShowcaseKMP:1", "target:Pods:KiftShowcaseKMP"),
            XcodeBuildReporter.resolveOutputTargets("script:target:Pods:KiftShowcaseKMP:1", buildId, nodeParents)
        )
    }
}
