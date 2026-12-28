package com.bennyhuo.kift.run

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleDeviceServiceTest {

    @Test
    fun parsesModernAndLegacyDevicectlDevicesFilteringSimulatorsNonIosAndUnpaired() {
        val sampleJson = """
            {
              "result": {
                "devices": [
                  {
                    "identifier": "SIM-COREDEVICE-1",
                    "hardwareProperties": { "udid": "SIM-1", "platform": "iOS", "reality": "simulated" },
                    "deviceProperties": { "name": "iPhone 18 Pro", "osVersionNumber": "27.0" },
                    "connectionProperties": { "pairingState": "paired", "tunnelState": "connected", "transportType": "sameMachine" }
                  },
                  {
                    "identifier": "D89B49D7-A339-5847-A386-2474F4134EEF",
                    "hardwareProperties": { "udid": "00008120-000878283EC0C01E", "platform": "iOS", "reality": "physical" },
                    "deviceProperties": { "name": "iPhone 14 Pro ", "osVersionNumber": "27.2.1" },
                    "connectionProperties": { "pairingState": "paired", "tunnelState": "connected", "transportType": "wired" },
                    "properties": {
                      "hardware": { "udid": "00008120-000878283EC0C01E", "platform": "iOS", "reality": "physical" },
                      "device": { "name": "iPhone 14 Pro ", "osVersionNumber": "27.2.1" },
                      "connection": { "pairingState": "paired", "state": "connected", "transportType": "wired" }
                    }
                  },
                  {
                    "identifier": "IPAD-COREDEVICE",
                    "properties": {
                      "hardware": { "udid": "00008110-IPAD", "platform": "iPadOS", "reality": "physical" },
                      "device": { "name": "iPad Pro M4", "osVersionNumber": "26.1" },
                      "connection": { "pairingState": "paired", "state": "disconnected", "transportType": "localNetwork" }
                    }
                  },
                  {
                    "identifier": "WATCH-PHYSICAL",
                    "properties": {
                      "hardware": { "udid": "WATCH-UDID", "platform": "watchOS", "reality": "physical" },
                      "device": { "name": "Apple Watch", "osVersionNumber": "11.0" },
                      "connection": { "pairingState": "paired", "state": "connected" }
                    }
                  },
                  {
                    "identifier": "UNPAIRED-IPHONE",
                    "properties": {
                      "hardware": { "udid": "UNPAIRED-UDID", "platform": "iOS", "reality": "physical" },
                      "device": { "name": "Stranger iPhone", "osVersionNumber": "27.0" },
                      "connection": { "pairingState": "unpaired", "state": "disconnected" }
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val physical = AppleDeviceService.parseDevicectlJson(sampleJson)
        assertEquals(2, physical.size)

        val iphone = physical[0]
        assertTrue(iphone.isPhysical)
        assertTrue(iphone.isConnected)
        assertEquals("00008120-000878283EC0C01E", iphone.udid)
        assertEquals("D89B49D7-A339-5847-A386-2474F4134EEF", iphone.devicectlIdentifier)
        assertEquals("iPhone 14 Pro", iphone.name)
        assertEquals("iPhone 14 Pro (iOS 27.2.1)", iphone.displayLabel())

        val ipad = physical[1]
        assertTrue(ipad.isPhysical)
        assertFalse(ipad.isConnected)
        assertEquals("iPad Pro M4 (iPadOS 26.1) [Disconnected]", ipad.displayLabel())
    }

    @Test
    fun parsesSimulatorsMergesWithPhysicalDevicesAndBuildsExecutionTargets() {
        val simctlJson = """
            {
              "devices": {
                "com.apple.CoreSimulator.SimRuntime.watchOS-11-0": [
                  { "udid": "WATCH-1", "name": "Apple Watch Series 10", "isAvailable": true, "state": "Booted" }
                ],
                "com.apple.CoreSimulator.SimRuntime.iOS-17-5": [
                  { "udid": "IOS17-IPHONE", "name": "iPhone 15", "isAvailable": true, "state": "Shutdown" }
                ],
                "com.apple.CoreSimulator.SimRuntime.iOS-27-0": [
                  { "udid": "UNAVAIL", "name": "iPhone 18 Unavailable", "isAvailable": false, "state": "Shutdown" },
                  { "udid": "IPAD-27", "name": "iPad Pro", "isAvailable": true, "state": "Shutdown" },
                  { "udid": "IPHONE-27-BOOTED", "name": "iPhone 18 Pro", "isAvailable": true, "state": "Booted" },
                  { "udid": "IPHONE-27-SHUT", "name": "iPhone 18 Pro Max", "isAvailable": true, "state": "Shutdown" }
                ]
              }
            }
        """.trimIndent()

        val simulators = AppleDeviceService.parseSimctlJson(simctlJson)
        assertEquals(4, simulators.size)

        val physical = listOf(
            AppleDeviceService.AppleDevice(
                AppleDeviceService.Kind.PHYSICAL_DEVICE,
                "PHYS-DISCONNECTED",
                "CORE-DISCONNECTED",
                "Backup iPhone",
                "iOS",
                "26.0",
                "Disconnected",
                "localNetwork"
            ),
            AppleDeviceService.AppleDevice(
                AppleDeviceService.Kind.PHYSICAL_DEVICE,
                "PHYS-CONNECTED",
                "CORE-CONNECTED",
                "My iPhone",
                "iOS",
                "27.2",
                "Connected",
                "wired"
            )
        )

        val merged = AppleDeviceService.mergeAndSortDevices(physical, simulators)
        assertEquals(
            listOf(
                "PHYS-CONNECTED",
                "IPHONE-27-BOOTED",
                "IPHONE-27-SHUT",
                "IPAD-27",
                "IOS17-IPHONE",
                "PHYS-DISCONNECTED"
            ),
            merged.map { it.udid }
        )

        assertEquals("PHYS-CONNECTED", AppleDeviceService.resolveFallbackDevice(merged)?.udid)
        assertEquals("IPHONE-27-BOOTED", AppleDeviceService.resolveFallbackDevice(merged.drop(1))?.udid)
        assertEquals("IPHONE-27-SHUT", AppleDeviceService.resolveFallbackDevice(merged.drop(2))?.udid)
        assertEquals("PHYS-DISCONNECTED", AppleDeviceService.resolveFallbackDevice(listOf(merged.last()))?.udid)
        assertNull(AppleDeviceService.resolveFallbackDevice(emptyList()))

        val physicalTarget = AppleExecutionTarget.DeviceTarget(merged.first())
        assertEquals("iOS Devices", physicalTarget.groupName)
        assertEquals("My iPhone (iOS 27.2)", physicalTarget.displayName)
        assertTrue(physicalTarget.isReady)

        val simTarget = AppleExecutionTarget.DeviceTarget(merged[1])
        assertEquals("iOS Simulators", simTarget.groupName)
        assertEquals("iPhone 18 Pro (iOS 27.0) [Booted]", simTarget.displayName)
        assertTrue(simTarget.isReady)

        val disconnectedTarget = AppleExecutionTarget.DeviceTarget(merged.last())
        assertEquals("Disconnected iOS Devices", disconnectedTarget.groupName)
        assertEquals("Backup iPhone (iOS 26.0) [Disconnected]", disconnectedTarget.displayName)
        assertTrue(disconnectedTarget.isReady)

        assertFalse(AppleExecutionTarget.Loading.isReady)
        assertFalse(AppleExecutionTarget.None.isReady)
        assertNotNull(AppleExecutionTarget.Loading.icon)
    }

    @Test
    fun treatsUnavailableWiredDeviceAsDisconnected() {
        val sampleJson = """
            {
              "result": {
                "devices": [
                  {
                    "identifier": "WIRED-UNAVAIL",
                    "properties": {
                      "hardware": { "udid": "00008120-UNAVAIL", "platform": "iOS", "reality": "physical" },
                      "device": { "name": "Unplugged iPhone", "osVersionNumber": "27.2" },
                      "connection": { "pairingState": "paired", "state": "unavailable", "transportType": "wired" }
                    }
                  },
                  {
                    "identifier": "WIRED-LEGACY",
                    "properties": {
                      "hardware": { "udid": "00008120-LEGACY", "platform": "iOS", "reality": "physical" },
                      "device": { "name": "Legacy Wired iPhone", "osVersionNumber": "27.2" },
                      "connection": { "pairingState": "paired", "transportType": "wired" }
                    }
                  }
                ]
              }
            }
        """.trimIndent()

        val devices = AppleDeviceService.parseDevicectlJson(sampleJson)
        assertEquals(2, devices.size)
        assertFalse(devices[0].isConnected)
        assertEquals("Disconnected", devices[0].state)
        assertTrue(devices[1].isConnected)
        assertEquals("Connected", devices[1].state)
    }

    @Test
    fun prioritizesRecentAndNewestSimulatorsAndKeepsDisconnectedPhysicalLast() {
        fun sim(udid: String, name: String, os: String, booted: Boolean) = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.SIMULATOR,
            udid,
            udid,
            name,
            "iOS",
            os,
            if (booted) "Booted" else "Shutdown"
        )

        val disconnected = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.PHYSICAL_DEVICE,
            "PHYS-OFF",
            "CORE-OFF",
            "Disconnected iPhone",
            "iOS",
            "27.2",
            "Disconnected",
            "localNetwork"
        )
        val connected = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.PHYSICAL_DEVICE,
            "PHYS-ON",
            "CORE-ON",
            "Connected iPhone",
            "iOS",
            "27.1",
            "Connected",
            "wired"
        )

        val sims = listOf(
            sim("BOOT-NEW", "iPhone 18 Pro", "27.0", true),
            sim("BOOT-USED", "iPhone 16", "27.0", true),
            sim("SHUT-SE", "iPhone SE (3rd generation)", "27.0", false),
            sim("SHUT-9", "iPhone 9", "27.0", false),
            sim("SHUT-16", "iPhone 16", "27.0", false),
            sim("SHUT-17", "iPhone 17", "27.0", false),
            sim("SHUT-18", "iPhone 18", "27.0", false),
            sim("SHUT-18-PRO", "iPhone 18 Pro", "27.0", false),
            sim("SHUT-18-PRO-MAX", "iPhone 18 Pro Max", "27.0", false),
            sim("SHUT-IPAD", "iPad Pro", "27.0", false),
            sim("SHUT-OLD-USED", "iPhone 15", "18.0", false),
            sim("SHUT-NEWER-USED", "iPhone 16", "18.0", false)
        )
        val recentUsed = mapOf(
            "BOOT-USED" to 500L,
            "SHUT-OLD-USED" to 200L,
            "SHUT-NEWER-USED" to 400L
        )

        val merged = AppleDeviceService.mergeAndSortDevices(listOf(disconnected, connected), sims, recentUsed)
        assertEquals(
            listOf(
                "PHYS-ON",
                "BOOT-USED",
                "BOOT-NEW",
                "SHUT-NEWER-USED",
                "SHUT-OLD-USED",
                "SHUT-18-PRO-MAX",
                "SHUT-18-PRO",
                "SHUT-18",
                "SHUT-17",
                "SHUT-16",
                "SHUT-9",
                "SHUT-SE",
                "SHUT-IPAD",
                "PHYS-OFF"
            ),
            merged.map { it.udid }
        )

        // With physical disconnected, default fallback jumps to most recently used booted simulator.
        val withoutConnected = AppleDeviceService.mergeAndSortDevices(listOf(disconnected), sims, recentUsed)
        assertEquals("BOOT-USED", AppleDeviceService.resolveFallbackDevice(withoutConnected)?.udid)
    }

    @Test
    fun reconcilesAutoTargetAcrossPlaceholderDisconnectAndReconnect() {
        val physOn = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.PHYSICAL_DEVICE, "P1", "C1", "iPhone", "iOS", "27.2", "Connected", "wired"
        )
        val physOff = physOn.copy(state = "Disconnected")
        val simBooted = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.SIMULATOR, "S1", "S1", "iPhone 18 Pro", "iOS", "27.0", "Booted"
        )
        val simShut = AppleDeviceService.AppleDevice(
            AppleDeviceService.Kind.SIMULATOR, "S2", "S2", "iPhone 17", "iOS", "27.0", "Shutdown"
        )

        // Placeholder switches to best device.
        assertEquals(
            "S1",
            AppleDeviceService.chooseAutoTarget(
                currentDevice = null,
                currentIsPlaceholder = true,
                previousDevices = emptyList(),
                updatedDevices = listOf(simBooted, simShut, physOff)
            )?.udid
        )

        // Disconnecting the currently selected physical device switches to booted simulator.
        assertEquals(
            "S1",
            AppleDeviceService.chooseAutoTarget(
                currentDevice = physOn,
                currentIsPlaceholder = false,
                previousDevices = listOf(physOn, simBooted, simShut),
                updatedDevices = listOf(simBooted, simShut, physOff)
            )?.udid
        )

        // Newly connecting a physical device while on a simulator promotes the physical device.
        assertEquals(
            "P1",
            AppleDeviceService.chooseAutoTarget(
                currentDevice = simBooted,
                currentIsPlaceholder = false,
                previousDevices = listOf(simBooted, simShut, physOff),
                updatedDevices = listOf(physOn, simBooted, simShut)
            )?.udid
        )

        // If physical device was already connected, keep the user's manual simulator choice.
        assertNull(
            AppleDeviceService.chooseAutoTarget(
                currentDevice = simBooted,
                currentIsPlaceholder = false,
                previousDevices = listOf(physOn, simBooted, simShut),
                updatedDevices = listOf(physOn, simBooted, simShut)
            )
        )

        // Never auto-switch to a disconnected physical device when simulators exist.
        assertEquals(
            "S1",
            AppleDeviceService.chooseAutoTarget(
                currentDevice = physOff,
                currentIsPlaceholder = false,
                previousDevices = listOf(physOff, simBooted),
                updatedDevices = listOf(simBooted, physOff)
            )?.udid
        )
    }

    @Test
    fun parsesAndSerializesRecentSimulatorUsageWithCap() {
        val raw = AppleDeviceService.serializeRecentUsage(
            mapOf("S1" to 100L, "S2" to 300L, "S3" to 200L, "BAD" to 0L),
            maxEntries = 2
        )
        assertEquals("S2=300;S3=200", raw)
        assertEquals(mapOf("S2" to 300L, "S3" to 200L), AppleDeviceService.parseRecentUsage(raw))
        assertTrue(AppleDeviceService.parseRecentUsage("malformed;=123;A=abc").isEmpty())
    }

    @Test
    fun extractsStableUsbFingerprintIgnoringVolatileCounters() {
        val base = """
            +-o Root  <class IORegistryEntry, id 0x100000100, retain 44>
              +-o AppleT8142USBXHCI@01000000  <class AppleT8142USBXHCI, id 0x10000056a, registered, matched, active, busy 0 (3796 ms), retain 212>
        """.trimIndent()
        val sameCountersChanged = """
            +-o Root  <class IORegistryEntry, id 0x100000100, retain 50>
              +-o AppleT8142USBXHCI@01000000  <class AppleT8142USBXHCI, id 0x10000056a, registered, matched, active, busy 1 (9999 ms), retain 300>
        """.trimIndent()
        val withIphone = base + "\n" +
            "    +-o iPhone@01100000  <class IOUSBHostDevice, id 0x100012345, registered, matched, active, busy 0 (12 ms), retain 15>"

        assertEquals(
            AppleDeviceService.extractUsbFingerprint(base),
            AppleDeviceService.extractUsbFingerprint(sameCountersChanged)
        )
        assertTrue(
            AppleDeviceService.extractUsbFingerprint(base) !=
                AppleDeviceService.extractUsbFingerprint(withIphone)
        )
    }
}
