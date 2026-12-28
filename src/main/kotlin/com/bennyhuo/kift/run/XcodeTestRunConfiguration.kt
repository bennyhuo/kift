package com.bennyhuo.kift.run

import com.bennyhuo.kift.AppleIcons
import com.intellij.execution.ExecutionTarget
import com.intellij.execution.Executor
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.configurations.TargetAwareRunProfile
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.Icon

/**
 * Run Configuration executing `xcodebuild test` for an `.xcworkspace` or `.xcodeproj` scheme
 * (supporting optional `-only-testing` and `-skip-testing` filters).
 */
class XcodeTestRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String
) : RunConfigurationBase<XcodeTestRunConfigurationOptions>(project, factory, name),
    TargetAwareRunProfile,
    AppleRunConfiguration {

    override fun getOptions(): XcodeTestRunConfigurationOptions =
        super.getOptions() as XcodeTestRunConfigurationOptions

    var workspacePath: String
        get() = options.workspacePath.orEmpty()
        set(value) {
            options.workspacePath = value
        }

    var scheme: String
        get() = options.scheme.orEmpty()
        set(value) {
            options.scheme = value
        }

    var testPlan: String
        get() = options.testPlan.orEmpty()
        set(value) {
            options.testPlan = value
        }

    var configuration: String
        get() = options.configuration?.takeIf { it.isNotBlank() } ?: "Debug"
        set(value) {
            options.configuration = value
        }

    var onlyTesting: String
        get() = options.onlyTesting.orEmpty()
        set(value) {
            options.onlyTesting = value
        }

    var skipTesting: String
        get() = options.skipTesting.orEmpty()
        set(value) {
            options.skipTesting = value
        }

    var extraBuildArgs: String
        get() = options.extraBuildArgs.orEmpty()
        set(value) {
            options.extraBuildArgs = value
        }

    var autoManaged: Boolean
        get() = options.autoManaged
        set(value) {
            options.autoManaged = value
        }

    override fun checkConfiguration() {
        val rawPath = workspacePath.trim()
        if (rawPath.isEmpty()) {
            throw RuntimeConfigurationError("Select an .xcworkspace or .xcodeproj path.")
        }
        val path = resolveWorkspacePath()
        val fileName = path.fileName?.toString().orEmpty()
        val isXcodeContainer = fileName.endsWith(".xcworkspace", ignoreCase = true) ||
            fileName.endsWith(".xcodeproj", ignoreCase = true)
        if (!isXcodeContainer || !Files.exists(path)) {
            throw RuntimeConfigurationError("Xcode workspace/project does not exist: $path")
        }
        if (scheme.isBlank()) {
            throw RuntimeConfigurationError("Specify a testable Xcode scheme name.")
        }
    }

    internal fun resolveWorkspacePath(): Path {
        val raw = Path.of(workspacePath.trim())
        val base = project.basePath?.let { Path.of(it) }
        return if (raw.isAbsolute || base == null) {
            raw.toAbsolutePath().normalize()
        } else {
            base.toAbsolutePath().normalize().resolve(raw).normalize()
        }
    }

    override fun getIcon(): Icon = AppleIcons.TargetTest

    override fun canRunOn(target: ExecutionTarget): Boolean = target is AppleExecutionTarget

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        XcodeTestRunConfigurationEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        XcodeTestRunProfileState(environment, this)
}
