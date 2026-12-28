package com.bennyhuo.kift.run

import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import java.nio.file.Path

/**
 * Pure detector for Swift (`XCTestCase` / Swift Testing `@Suite` & `@Test`) and Objective-C
 * (`XCTestCase`) test classes and methods so editor gutter icons can run individual tests via
 * `xcodebuild test -only-testing:<Target>/<Class>[/<Method>]`.
 */
object XcodeTestSourceDetector {
    data class DetectedTest(
        val lineZeroBased: Int,
        val className: String,
        val methodName: String?
    ) {
        val displayName: String
            get() = if (methodName != null) "$className.$methodName()" else className

        fun toOnlyTestingSpecifier(targetName: String): String =
            if (methodName != null) "$targetName/$className/$methodName" else "$targetName/$className"
    }

    private val SWIFT_XCTEST_CLASS = Regex(
        """^\s*(?:(?:public|internal|private|fileprivate|open|final|@MainActor)\s+)*class\s+([A-Za-z_][A-Za-z0-9_]*)\s*:[^{]*\bXCTestCase\b"""
    )
    private val SWIFT_SUITE_TYPE = Regex(
        """^\s*(?:(?:public|internal|private|fileprivate|open|final|@MainActor)\s+)*(?:struct|class|actor)\s+([A-Za-z_][A-Za-z0-9_]*)\b"""
    )
    private val SWIFT_XCTEST_METHOD = Regex(
        """^\s*(?:(?:override|public|internal|open|final|@MainActor)\s+)*func\s+(test[A-Za-z0-9_]*)\s*\(\s*\)"""
    )
    private val SWIFT_TESTING_FUNC = Regex(
        """^\s*(?:(?:public|internal|private|fileprivate|open|final|@MainActor)\s+)*func\s+([A-Za-z_][A-Za-z0-9_]*)\s*\("""
    )
    private val OBJC_XCTEST_INTERFACE = Regex(
        """^\s*@interface\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*XCTestCase\b"""
    )
    private val OBJC_IMPL = Regex(
        """^\s*@implementation\s+([A-Za-z_][A-Za-z0-9_]*)\b"""
    )
    private val OBJC_TEST_METHOD = Regex(
        """^\s*-\s*\(\s*void\s*\)\s*(test[A-Za-z0-9_]*)\b"""
    )

    fun detectTestDeclarations(sourceText: CharSequence, isObjC: Boolean): List<DetectedTest> {
        val lines = sourceText.split('\n')
        return if (isObjC) detectObjCTests(lines) else detectSwiftTests(lines)
    }

    private fun detectSwiftTests(lines: List<String>): List<DetectedTest> {
        val result = mutableListOf<DetectedTest>()
        var currentClass: String? = null
        var currentClassIsXcTest = false
        var classBraceDepth = 0
        var braceDepth = 0
        var pendingSuiteAttr = false
        var pendingTestAttr = false

        for ((idx, rawLine) in lines.withIndex()) {
            val line = rawLine.substringBefore("//")
            val trimmed = line.trim()

            if (trimmed.startsWith("@Suite")) {
                pendingSuiteAttr = true
            }
            if (trimmed.startsWith("@Test")) {
                pendingTestAttr = true
            }

            val xcMatch = SWIFT_XCTEST_CLASS.find(line)
            if (xcMatch != null) {
                val cls = xcMatch.groupValues[1]
                currentClass = cls
                currentClassIsXcTest = true
                classBraceDepth = braceDepth
                pendingSuiteAttr = false
                result.add(DetectedTest(idx, cls, null))
            } else if (pendingSuiteAttr) {
                val suiteMatch = SWIFT_SUITE_TYPE.find(line)
                if (suiteMatch != null) {
                    val cls = suiteMatch.groupValues[1]
                    currentClass = cls
                    currentClassIsXcTest = false
                    classBraceDepth = braceDepth
                    pendingSuiteAttr = false
                    result.add(DetectedTest(idx, cls, null))
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("@")) {
                    pendingSuiteAttr = false
                }
            }

            if (currentClass != null) {
                if (pendingTestAttr) {
                    val funcMatch = SWIFT_TESTING_FUNC.find(line)
                    if (funcMatch != null) {
                        result.add(DetectedTest(idx, currentClass, funcMatch.groupValues[1]))
                        pendingTestAttr = false
                    } else if (trimmed.isNotEmpty() && !trimmed.startsWith("@")) {
                        pendingTestAttr = false
                    }
                } else if (currentClassIsXcTest) {
                    val methodMatch = SWIFT_XCTEST_METHOD.find(line)
                    if (methodMatch != null) {
                        result.add(DetectedTest(idx, currentClass, methodMatch.groupValues[1]))
                    }
                }
            } else if (pendingTestAttr) {
                val funcMatch = SWIFT_TESTING_FUNC.find(line)
                if (funcMatch != null) {
                    result.add(DetectedTest(idx, "", funcMatch.groupValues[1]))
                    pendingTestAttr = false
                } else if (trimmed.isNotEmpty() && !trimmed.startsWith("@")) {
                    pendingTestAttr = false
                }
            }

            braceDepth += countBraces(line)
            if (currentClass != null && braceDepth <= classBraceDepth && '}' in line) {
                currentClass = null
                currentClassIsXcTest = false
            }
        }
        return result
    }

    private fun detectObjCTests(lines: List<String>): List<DetectedTest> {
        val result = mutableListOf<DetectedTest>()
        val knownXcTestClasses = hashSetOf<String>()
        var currentImplClass: String? = null

        for ((idx, rawLine) in lines.withIndex()) {
            val line = rawLine.substringBefore("//")
            OBJC_XCTEST_INTERFACE.find(line)?.let { m ->
                val cls = m.groupValues[1]
                knownXcTestClasses.add(cls)
                result.add(DetectedTest(idx, cls, null))
            }
            OBJC_IMPL.find(line)?.let { m ->
                val cls = m.groupValues[1]
                if (cls in knownXcTestClasses || cls.endsWith("Test") || cls.endsWith("Tests")) {
                    currentImplClass = cls
                    if (cls !in knownXcTestClasses) {
                        result.add(DetectedTest(idx, cls, null))
                    }
                } else {
                    currentImplClass = null
                }
            }
            if (line.trim() == "@end") {
                currentImplClass = null
            }
            val owner = currentImplClass
            if (owner != null) {
                OBJC_TEST_METHOD.find(line)?.let { m ->
                    result.add(DetectedTest(idx, owner, m.groupValues[1]))
                }
            }
        }
        return result
    }

    private fun countBraces(line: String): Int {
        var delta = 0
        var inString = false
        var escaped = false
        for (ch in line) {
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') delta++ else if (ch == '}') delta--
            }
        }
        return delta
    }
}

/**
 * Adds green Run gutter icons next to Swift (`XCTestCase` / `@Test`) and Objective-C (`XCTestCase`)
 * test classes and methods in active Apple workspaces.
 */
class XcodeTestLineMarkerProvider : LineMarkerProvider {
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(
        elements: MutableList<out PsiElement>,
        result: MutableCollection<in LineMarkerInfo<*>>
    ) {
        val file: PsiFile = elements.firstOrNull()?.containingFile ?: return
        val vFile = file.virtualFile ?: return
        if (!vFile.isInLocalFileSystem) return

        val fileName = vFile.name.lowercase()
        val isSwift = fileName.endsWith(".swift")
        val isObjC = fileName.endsWith(".m") || fileName.endsWith(".mm")
        if (!isSwift && !isObjC) return

        val project = file.project
        val filePath = try {
            vFile.toNioPath().toAbsolutePath().normalize()
        } catch (_: UnsupportedOperationException) {
            return
        }

        val service = project.getService(AppleWorkspaceService::class.java) ?: return
        val match = findOwningTestContext(service.snapshots(), filePath) ?: return
        val document = FileDocumentManager.getInstance().getDocument(vFile) ?: return
        val tests = XcodeTestSourceDetector.detectTestDeclarations(document.charsSequence, isObjC)
        if (tests.isEmpty()) return

        val elementSet = HashSet<PsiElement>(elements)
        val chars = document.charsSequence
        for (test in tests) {
            if (test.lineZeroBased < 0 || test.lineZeroBased >= document.lineCount) continue
            val lineStart = document.getLineStartOffset(test.lineZeroBased)
            val lineEnd = document.getLineEndOffset(test.lineZeroBased)
            val nonWsOffset = firstNonWhitespaceOffset(chars, lineStart, lineEnd)
            if (nonWsOffset >= chars.length) continue
            val anchor = file.findElementAt(nonWsOffset) ?: continue
            if (anchor !in elementSet) continue

            // Use the line's own non-whitespace TextRange instead of `anchor.textRange`:
            // for plain-text/KiftSwift files, `anchor` is a single PsiPlainTextImpl spanning 0..EOF,
            // so `anchor.textRange` would bunch every gutter icon onto line 1.
            val rangeEnd = minOf(maxOf(nonWsOffset + 1, lineEnd), chars.length)
            val markerRange = TextRange(nonWsOffset, rangeEnd)

            val onlyTesting = if (test.className.isNotEmpty()) {
                test.toOnlyTestingSpecifier(match.target.name)
            } else {
                "${match.target.name}/${test.methodName.orEmpty()}"
            }

            result.add(
                LineMarkerInfo(
                    anchor,
                    markerRange,
                    AllIcons.RunConfigurations.TestState.Run,
                    { "Run '${test.displayName}' via Xcode Test (Kift)" },
                    { _, _ ->
                        runSingleXcodeTest(project, match.snapshot, match.schemeName, test.displayName, onlyTesting)
                    },
                    GutterIconRenderer.Alignment.LEFT,
                    { "Run ${test.displayName}" }
                )
            )
        }
    }

    private data class OwningTestContext(
        val snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        val target: AppleWorkspaceModel.TargetInfo,
        val schemeName: String
    )

    private fun findOwningTestContext(
        snapshots: List<AppleWorkspaceModel.WorkspaceSnapshot>,
        filePath: Path
    ): OwningTestContext? {
        for (snap in snapshots) {
            if (snap.kind == AppleWorkspaceModel.Kind.SWIFT_PACKAGE) continue
            for (proj in snap.projects) {
                for (target in proj.targets) {
                    val owns = target.swiftFiles.any { it == filePath } || target.cLikeFiles.any { it == filePath }
                    if (!owns) continue
                    val testable = XcodeSchemeReader.discoverTestableSchemes(snap, includeHiddenPods = true)
                    val matchedScheme = testable.firstOrNull {
                        it.blueprintName.equals(target.name, ignoreCase = true) ||
                            it.name.equals(target.name, ignoreCase = true)
                    } ?: testable.firstOrNull { !it.fromPods }
                        ?: testable.firstOrNull()
                        ?: continue
                    return OwningTestContext(snap, target, matchedScheme.name)
                }
            }
        }
        return null
    }

    private fun firstNonWhitespaceOffset(text: CharSequence, lineStart: Int, lineEnd: Int): Int {
        var offset = lineStart
        while (offset < lineEnd && offset < text.length && text[offset].isWhitespace()) {
            offset++
        }
        return offset
    }

    private fun runSingleXcodeTest(
        project: Project,
        snapshot: AppleWorkspaceModel.WorkspaceSnapshot,
        schemeName: String,
        displayName: String,
        onlyTesting: String
    ) {
        val runManager = RunManager.getInstance(project)
        val type = XcodeTestRunConfigurationType.getInstance()
        val factory = type.configurationFactories.first()
        val storedPath = AppleWorkspaceService.storageKey(
            project.basePath?.let { Path.of(it) },
            AppleWorkspaceService.canonicalPath(snapshot.entry)
        )

        val existing = runManager.getConfigurationSettingsList(type).firstOrNull { settings ->
            val cfg = settings.configuration as? XcodeTestRunConfiguration ?: return@firstOrNull false
            cfg.scheme == schemeName && cfg.onlyTesting == onlyTesting
        }
        val settings = existing ?: runManager.createConfiguration(displayName, factory).also { created ->
            val cfg = created.configuration as XcodeTestRunConfiguration
            cfg.workspacePath = storedPath
            cfg.scheme = schemeName
            cfg.configuration = "Debug"
            cfg.onlyTesting = onlyTesting
            cfg.autoManaged = false
            runManager.setTemporaryConfiguration(created)
        }
        runManager.selectedConfiguration = settings
        ProgramRunnerUtil.executeConfiguration(settings, DefaultRunExecutor.getRunExecutorInstance())
    }
}
