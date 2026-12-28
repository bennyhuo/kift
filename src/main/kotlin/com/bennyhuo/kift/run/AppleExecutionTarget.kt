package com.bennyhuo.kift.run

import com.bennyhuo.kift.AppleIcons
import com.intellij.execution.ExecutionTarget
import com.intellij.execution.configurations.RunConfiguration
import java.util.Locale
import javax.swing.Icon

/**
 * Toolbar [ExecutionTarget] entries exposed for [XcodeAppRunConfiguration].
 */
sealed class AppleExecutionTarget : ExecutionTarget() {
    override fun canRun(configuration: RunConfiguration): Boolean =
        configuration is AppleRunConfiguration

    class DeviceTarget(val device: AppleDeviceService.AppleDevice) : AppleExecutionTarget() {
        override fun getId(): String =
            "kift.apple.${device.kind.name.lowercase(Locale.ROOT)}.${device.udid}"

        override fun getDisplayName(): String = device.displayLabel()

        override fun getGroupName(): String = when {
            device.isPhysical && device.isConnected -> "iOS Devices"
            device.isPhysical -> "Disconnected iOS Devices"
            else -> "iOS Simulators"
        }

        override fun getIcon(): Icon =
            if (device.isPhysical) AppleIcons.IosDevice else AppleIcons.IosSimulator

        override fun isReady(): Boolean = true
    }

    data object Loading : AppleExecutionTarget() {
        override fun getId(): String = "kift.apple.loading"

        override fun getDisplayName(): String = "Loading Apple Devices…"

        override fun getIcon(): Icon = AppleIcons.Xcode

        override fun isReady(): Boolean = false
    }

    data object None : AppleExecutionTarget() {
        override fun getId(): String = "kift.apple.none"

        override fun getDisplayName(): String = "No iOS Devices or Simulators"

        override fun getIcon(): Icon = AppleIcons.IosSimulator

        override fun isReady(): Boolean = false
    }
}
