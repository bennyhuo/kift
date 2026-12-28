package com.bennyhuo.kift.run

import com.bennyhuo.kift.AppleIcons
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationType
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.NotNullLazyValue

/**
 * Run Configuration type for executing native iOS XCTest / Swift Testing targets via
 * `xcodebuild test` with IntelliJ's native test runner tree UI.
 */
class XcodeTestRunConfigurationType : ConfigurationTypeBase(
    ID,
    "Xcode Test (Kift)",
    "Run XCTest and Swift Testing targets on an iOS simulator or physical device",
    NotNullLazyValue.lazy { AppleIcons.TargetTest }
) {
    init {
        addFactory(Factory(this))
    }

    class Factory(type: ConfigurationType) : ConfigurationFactory(type) {
        override fun getId(): String = ID

        override fun createTemplateConfiguration(project: Project): RunConfiguration =
            XcodeTestRunConfiguration(project, this, "Xcode Test")

        override fun getOptionsClass(): Class<XcodeTestRunConfigurationOptions> =
            XcodeTestRunConfigurationOptions::class.java
    }

    companion object {
        const val ID = "KiftXcodeTestRunConfiguration"

        fun getInstance(): XcodeTestRunConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(XcodeTestRunConfigurationType::class.java)
    }
}
