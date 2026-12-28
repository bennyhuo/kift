package com.bennyhuo.kift.run

import com.intellij.execution.configurations.RunConfigurationOptions

/**
 * Persistent options for [XcodeAppRunConfiguration].
 */
class XcodeAppRunConfigurationOptions : RunConfigurationOptions() {
    var workspacePath: String? by string("")
    var scheme: String? by string("")
    var configuration: String? by string("Debug")
    var simulatorUdid: String? by string("")
    var productKind: String? by string("")
    var extraBuildArgs: String? by string("")
    var launchArgs: String? by string("")
    var autoManaged: Boolean by property(false)
}
