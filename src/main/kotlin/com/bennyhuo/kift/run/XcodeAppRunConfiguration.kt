package com.bennyhuo.kift.run

import com.bennyhuo.kift.AppleIcons
import com.bennyhuo.kift.workspace.AppleWorkspaceModel
import com.bennyhuo.kift.workspace.AppleWorkspaceService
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
 * Run Configuration targeting a `.xcworkspace` or `.xcodeproj` scheme (including external workspaces).
 */
class XcodeAppRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String
) : RunConfigurationBase<XcodeAppRunConfigurationOptions>(project, factory, name),
    TargetAwareRunProfile,
    AppleRunConfiguration {

    override fun getOptions(): XcodeAppRunConfigurationOptions =
        super.getOptions() as XcodeAppRunConfigurationOptions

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

    var configuration: String
        get() = options.configuration?.takeIf { it.isNotBlank() } ?: "Debug"
        set(value) {
            options.configuration = value
        }

    var productKind: AppleWorkspaceModel.ProductKind
        get() = resolveProductKind()
        set(value) {
            options.productKind = value.name
        }

    internal val hasStoredProductKind: Boolean
        get() = !options.productKind.isNullOrBlank()

    var extraBuildArgs: String
        get() = options.extraBuildArgs.orEmpty()
        set(value) {
            options.extraBuildArgs = value
        }

    var launchArgs: String
        get() = options.launchArgs.orEmpty()
        set(value) {
            options.launchArgs = value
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
            throw RuntimeConfigurationError("Specify an Xcode scheme name.")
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

    override fun getIcon(): Icon = AppleIcons.forProductKind(resolveProductKind())

    override fun canRunOn(target: ExecutionTarget): Boolean = target is AppleExecutionTarget

    internal fun resolveProductKind(): AppleWorkspaceModel.ProductKind {
        AppleWorkspaceModel.ProductKind.fromStoredName(options.productKind)?.let { return it }
        if (workspacePath.isNotBlank() && scheme.isNotBlank()) {
            val canonicalEntry = AppleWorkspaceService.canonicalPath(resolveWorkspacePath())
            val snapshot = project.getService(AppleWorkspaceService::class.java)
                ?.snapshots()
                ?.firstOrNull { AppleWorkspaceService.canonicalPath(it.entry) == canonicalEntry }
            if (snapshot != null) {
                for (proj in snapshot.projects) {
                    val target = proj.targets.firstOrNull { it.name.equals(scheme, ignoreCase = true) }
                    if (target != null) return target.productKind
                }
            }
        }
        return AppleWorkspaceModel.ProductKind.APPLICATION
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> =
        XcodeAppRunConfigurationEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        XcodeAppRunProfileState(environment, this)
}
