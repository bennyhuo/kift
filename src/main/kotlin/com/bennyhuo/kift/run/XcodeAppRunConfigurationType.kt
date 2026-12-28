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
 * Run Configuration type for building and launching any imported or external Xcode app
 * on a connected iOS device or iOS Simulator via `xcodebuild`, `devicectl`, and `simctl`.
 */
class XcodeAppRunConfigurationType : ConfigurationTypeBase(
    ID,
    "Xcode App (Kift)",
    "Build and run an Xcode target on an iOS device or simulator",
    NotNullLazyValue.lazy { AppleIcons.Xcode }
) {
    init {
        addFactory(Factory(this))
    }

    class Factory(type: ConfigurationType) : ConfigurationFactory(type) {
        override fun getId(): String = ID

        override fun createTemplateConfiguration(project: Project): RunConfiguration =
            XcodeAppRunConfiguration(project, this, "Xcode App")

        override fun getOptionsClass(): Class<XcodeAppRunConfigurationOptions> =
            XcodeAppRunConfigurationOptions::class.java
    }

    companion object {
        const val ID = "KiftXcodeAppRunConfiguration"

        fun getInstance(): XcodeAppRunConfigurationType =
            ConfigurationTypeUtil.findConfigurationType(XcodeAppRunConfigurationType::class.java)
    }
}
