package com.bennyhuo.kift.run

import com.intellij.execution.configurations.RunConfigurationOptions

/**
 * Persistent options for [XcodeTestRunConfiguration].
 */
class XcodeTestRunConfigurationOptions : RunConfigurationOptions() {
    var workspacePath: String? by string("")
    var scheme: String? by string("")
    var testPlan: String? by string("")
    var configuration: String? by string("Debug")
    var onlyTesting: String? by string("")
    var skipTesting: String? by string("")
    var extraBuildArgs: String? by string("")
    var autoManaged: Boolean by property(false)
}
