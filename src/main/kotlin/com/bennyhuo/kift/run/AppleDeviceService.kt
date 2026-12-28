package com.bennyhuo.kift.run

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.ExecutionTargetManager
import com.intellij.execution.RunManager
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.util.concurrency.AppExecutorUtil
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Application service discovering connected physical iOS devices (`xcrun devicectl`) and
 * available iOS Simulators (`xcrun simctl`) without blocking the EDT.
 *
 * Uses a lightweight hybrid monitor (fast `ioreg -p IOUSB -w0` USB topology polling plus
 * periodic background discovery) so physical connect/disconnect transitions update quickly
 * with minimal CPU overhead.
 */
@Service(Service.Level.APP)
class AppleDeviceService : Disposable {
    enum class Kind {
        PHYSICAL_DEVICE,
        SIMULATOR
    }

    data class AppleDevice(
        val kind: Kind,
        val udid: String,
        val coreDeviceId: String,
        val name: String,
        val platform: String,
        val osVersion: String,
        val state: String,
        val transportType: String = ""
    ) {
        val isPhysical: Boolean
            get() = kind == Kind.PHYSICAL_DEVICE

        val isBooted: Boolean
            get() = state.equals("Booted", ignoreCase = true)

        val isConnected: Boolean
            get() = isPhysical && (
                state.equals("Connected", ignoreCase = true) ||
                    state.equals("Available", ignoreCase = true)
                )

        val devicectlIdentifier: String
            get() = coreDeviceId.ifBlank { udid }

        fun displayLabel(): String {
            val osSuffix = if (osVersion.isNotBlank()) " ($platform $osVersion)" else " ($platform)"
            val statusSuffix = when {
                isPhysical && !isConnected -> " [Disconnected]"
                !isPhysical && isBooted -> " [Booted]"
                else -> ""
            }
            return "$name$osSuffix$statusSuffix"
        }
    }

    @Volatile
    private var cachedPhysical: List<AppleDevice> = emptyList()

    @Volatile
    private var cachedSimulators: List<AppleDevice> = emptyList()

    @Volatile
    private var cachedDevices: List<AppleDevice> = emptyList()

    @Volatile
    private var lastRefreshMs: Long = 0L

    @Volatile
    private var lastUsbFingerprint: String? = null

    private val recentUsedMs: ConcurrentHashMap<String, Long> = ConcurrentHashMap(loadPersistedRecentUsage())
    private val loadedOnce = AtomicBoolean(false)
    private val refreshing = AtomicBoolean(false)
    private val pendingFullRefresh = AtomicBoolean(false)
    private val pendingPhysicalRefresh = AtomicBoolean(false)
    private val monitorStarted = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private val suppressUsageRecording = AtomicBoolean(false)
    private val monitorFuture = AtomicReference<ScheduledFuture<*>?>()
    private val usbFollowUpFuture = AtomicReference<ScheduledFuture<*>?>()

    val hasLoadedOnce: Boolean
        get() = loadedOnce.get()

    fun getCachedDevices(projectToNotify: Project? = null): List<AppleDevice> {
        ensureMonitorStarted()
        val now = System.currentTimeMillis()
        if (!loadedOnce.get() || now - lastRefreshMs > CACHE_TTL_MS) {
            refreshAsync(projectToNotify)
        }
        return cachedDevices
    }

    fun refreshIfStale(projectToNotify: Project? = null, maxAgeMs: Long = STALE_ON_ACTIVATE_MS) {
        ensureMonitorStarted()
        if (!loadedOnce.get() || System.currentTimeMillis() - lastRefreshMs > maxAgeMs) {
            refreshAsync(projectToNotify)
        }
    }

    fun refreshAsync(projectToNotify: Project? = null, force: Boolean = false) {
        if (disposed.get()) return
        ensureMonitorStarted()
        if (!refreshing.compareAndSet(false, true)) {
            // Queue a follow-up full refresh so connect/disconnect events during an active probe are never dropped.
            pendingFullRefresh.set(true)
            return
        }
        startRefreshTask(physicalOnly = false, projectToNotify = projectToNotify, force = force)
    }

    fun refreshPhysicalAsync(projectToNotify: Project? = null) {
        if (disposed.get()) return
        ensureMonitorStarted()
        if (!loadedOnce.get()) {
            refreshAsync(projectToNotify)
            return
        }
        if (!refreshing.compareAndSet(false, true)) {
            pendingPhysicalRefresh.set(true)
            return
        }
        startRefreshTask(physicalOnly = true, projectToNotify = projectToNotify, force = false)
    }

    fun recordDeviceUsed(device: AppleDevice, nowMs: Long = System.currentTimeMillis()) {
        if (device.isPhysical || suppressUsageRecording.get()) return
        recentUsedMs[device.udid] = nowMs
        persistRecentUsage(recentUsedMs)
        val previous = cachedDevices
        if (previous.isEmpty()) return
        val resorted = mergeAndSortDevices(cachedPhysical, cachedSimulators, snapshotRecentUsage())
        if (resorted != previous) {
            cachedDevices = resorted
            ApplicationManager.getApplication()?.invokeLater {
                for (project in ProjectManager.getInstance().openProjects) {
                    if (!project.isDisposed) {
                        ExecutionTargetManager.update(project)
                    }
                }
            }
        }
    }

    fun listDevicesBlocking(): List<AppleDevice> {
        val (physical, simulators) = queryDevicesInParallel()
        return applyDiscoveryResult(physical, simulators)
    }

    override fun dispose() {
        disposed.set(true)
        monitorFuture.getAndSet(null)?.cancel(false)
        usbFollowUpFuture.getAndSet(null)?.cancel(false)
    }

    private fun startRefreshTask(physicalOnly: Boolean, projectToNotify: Project?, force: Boolean) {
        ApplicationManager.getApplication().executeOnPooledThread {
            var changed = false
            var firstLoad = false
            var previous: List<AppleDevice> = emptyList()
            var updated: List<AppleDevice> = emptyList()
            try {
                previous = cachedDevices
                updated = if (physicalOnly && loadedOnce.get()) {
                    val physical = queryPhysicalDevices()
                    applyDiscoveryResult(physical, cachedSimulators)
                } else {
                    val (physical, simulators) = queryDevicesInParallel()
                    applyDiscoveryResult(physical, simulators)
                }
                firstLoad = !physicalOnly && previous.isEmpty() && loadedOnce.get()
                changed = updated != previous
            } finally {
                refreshing.set(false)
            }
            if (firstLoad || force || changed) {
                notifyProjects(projectToNotify, previous, updated)
            }
            drainPendingRefresh(projectToNotify)
        }
    }

    private fun drainPendingRefresh(projectToNotify: Project?) {
        if (disposed.get()) return
        val runFull = pendingFullRefresh.getAndSet(false)
        val runPhysical = pendingPhysicalRefresh.getAndSet(false)
        when {
            runFull -> refreshAsync(projectToNotify)
            runPhysical -> refreshPhysicalAsync(projectToNotify)
        }
    }

    private fun applyDiscoveryResult(
        physical: List<AppleDevice>,
        simulators: List<AppleDevice>
    ): List<AppleDevice> {
        val merged = mergeAndSortDevices(physical, simulators, snapshotRecentUsage())
        cachedPhysical = physical
        cachedSimulators = simulators
        cachedDevices = merged
        lastRefreshMs = System.currentTimeMillis()
        loadedOnce.set(true)
        return merged
    }

    private fun queryDevicesInParallel(): Pair<List<AppleDevice>, List<AppleDevice>> {
        val app = ApplicationManager.getApplication()
        if (app == null) {
            return queryPhysicalDevices() to querySimulators()
        }
        val executor = AppExecutorUtil.getAppExecutorService()
        val physicalFuture = CompletableFuture.supplyAsync(::queryPhysicalDevices, executor)
        val simulatorFuture = CompletableFuture.supplyAsync(::querySimulators, executor)
        return physicalFuture.join() to simulatorFuture.join()
    }

    private fun queryPhysicalDevices(): List<AppleDevice> =
        runXcrun(8L, "devicectl", "list", "devices", "--json-output", "-")
            ?.let(::parseDevicectlJson)
            .orEmpty()

    private fun querySimulators(): List<AppleDevice> =
        runXcrun(6L, "simctl", "list", "devices", "available", "-j")
            ?.let(::parseSimctlJson)
            .orEmpty()

    private fun notifyProjects(
        projectToNotify: Project?,
        previous: List<AppleDevice>,
        updated: List<AppleDevice>
    ) {
        val app = ApplicationManager.getApplication() ?: return
        app.invokeLater {
            if (disposed.get()) return@invokeLater
            val openProjects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
            val targets = if (projectToNotify != null && !projectToNotify.isDisposed && projectToNotify !in openProjects) {
                openProjects + projectToNotify
            } else {
                openProjects
            }
            for (project in targets) {
                reconcileProjectTarget(project, previous, updated)
            }
        }
    }

    private fun reconcileProjectTarget(
        project: Project,
        previous: List<AppleDevice>,
        updated: List<AppleDevice>
    ) {
        ExecutionTargetManager.update(project)
        val selectedConfig = RunManager.getInstance(project).selectedConfiguration?.configuration
        if (selectedConfig !is AppleRunConfiguration) return

        val currentTarget = ExecutionTargetManager.getActiveTarget(project)
        val currentDevice = (currentTarget as? AppleExecutionTarget.DeviceTarget)?.device
        val currentIsPlaceholder = currentTarget !is AppleExecutionTarget.DeviceTarget
        val chosen = chooseAutoTarget(currentDevice, currentIsPlaceholder, previous, updated) ?: return
        withSuppressedUsageRecording {
            ExecutionTargetManager.setActiveTarget(project, AppleExecutionTarget.DeviceTarget(chosen))
        }
    }

    private fun withSuppressedUsageRecording(block: () -> Unit) {
        val wasSuppressed = suppressUsageRecording.getAndSet(true)
        try {
            block()
        } finally {
            suppressUsageRecording.set(wasSuppressed)
        }
    }

    private fun ensureMonitorStarted() {
        if (disposed.get() || ApplicationManager.getApplication() == null) return
        if (!monitorStarted.compareAndSet(false, true)) return
        val future = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay(
            ::monitorTick,
            MONITOR_INTERVAL_MS,
            MONITOR_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
        monitorFuture.set(future)
    }

    private fun monitorTick() {
        if (disposed.get()) return
        try {
            val openProjects = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
            if (openProjects.isEmpty()) return

            var hasAnyXcodeConfig = false
            var hasSelectedXcodeConfig = false
            for (project in openProjects) {
                val runManager = RunManager.getInstance(project)
                if (runManager.selectedConfiguration?.configuration is AppleRunConfiguration) {
                    hasAnyXcodeConfig = true
                    hasSelectedXcodeConfig = true
                    break
                }
                if (runManager.allConfigurationsList.any { it is AppleRunConfiguration }) {
                    hasAnyXcodeConfig = true
                }
            }
            if (!hasAnyXcodeConfig) return

            // Poll lightweight `ioreg -p IOUSB -w0` (~4ms) to detect physical USB attach/detach immediately.
            val ioregOutput = runCommand(2L, "/usr/sbin/ioreg", "-p", "IOUSB", "-w0")
            if (ioregOutput != null) {
                val fingerprint = extractUsbFingerprint(ioregOutput)
                val previous = lastUsbFingerprint
                lastUsbFingerprint = fingerprint
                if (previous != null && fingerprint != previous) {
                    refreshPhysicalAsync()
                    scheduleUsbFollowUpRefresh()
                    return
                }
            }

            // Periodic full refresh catches Wi-Fi physical devices and Simulator boot/shutdown changes.
            val interval = if (hasSelectedXcodeConfig) ACTIVE_POLL_INTERVAL_MS else BACKGROUND_POLL_INTERVAL_MS
            if (System.currentTimeMillis() - lastRefreshMs >= interval) {
                refreshAsync()
            }
        } catch (_: Throwable) {
            // Never let an unexpected exception kill the scheduled executor loop.
        }
    }

    private fun scheduleUsbFollowUpRefresh() {
        usbFollowUpFuture.getAndSet(null)?.cancel(false)
        val future = AppExecutorUtil.getAppScheduledExecutorService().schedule(
            {
                if (!disposed.get()) {
                    refreshPhysicalAsync()
                }
            },
            USB_FOLLOW_UP_DELAY_MS,
            TimeUnit.MILLISECONDS
        )
        usbFollowUpFuture.set(future)
    }

    private fun snapshotRecentUsage(): Map<String, Long> = HashMap(recentUsedMs)

    companion object {
        private const val CACHE_TTL_MS = 5_000L
        private const val STALE_ON_ACTIVATE_MS = 1_500L
        private const val MONITOR_INTERVAL_MS = 1_500L
        private const val USB_FOLLOW_UP_DELAY_MS = 2_500L
        private const val ACTIVE_POLL_INTERVAL_MS = 5_000L
        private const val BACKGROUND_POLL_INTERVAL_MS = 15_000L
        private const val RECENT_SIMULATORS_KEY = "kift.apple.recentSimulators"
        private const val MAX_RECENT_SIMULATORS = 50
        private val RUNTIME_VERSION_REGEX = Regex("SimRuntime\\.iOS-([0-9]+(?:-[0-9]+)*)$")
        private val IOREG_NODE_REGEX = Regex("^\\s*\\+-o\\s+(.+?)\\s+<class\\s+([^,>]+),\\s+id\\s+(0x[0-9a-fA-F]+)")
        private val NAME_TOKEN_REGEX = Regex("[0-9]+|[a-z]+")

        fun getInstance(): AppleDeviceService =
            ApplicationManager.getApplication().getService(AppleDeviceService::class.java)

        fun resolveFallbackDevice(devices: List<AppleDevice>): AppleDevice? {
            if (devices.isEmpty()) return null
            return devices.firstOrNull { it.isConnected }
                ?: devices.firstOrNull { !it.isPhysical && it.isBooted }
                ?: devices.firstOrNull { !it.isPhysical }
                ?: devices.firstOrNull()
        }

        /**
         * Determines whether the toolbar active execution target should automatically switch
         * after a device discovery refresh.
         */
        internal fun chooseAutoTarget(
            currentDevice: AppleDevice?,
            currentIsPlaceholder: Boolean,
            previousDevices: List<AppleDevice>,
            updatedDevices: List<AppleDevice>
        ): AppleDevice? {
            val best = resolveFallbackDevice(updatedDevices) ?: return null
            if (currentIsPlaceholder) return best

            val currentUpdated = updatedDevices.find { it.udid == currentDevice?.udid }
            if (currentDevice != null && currentDevice.isPhysical &&
                (currentUpdated == null || !currentUpdated.isConnected)
            ) {
                if (best.isConnected || !best.isPhysical) return best
            }

            val newlyConnectedPhysical = updatedDevices.any { candidate ->
                candidate.isConnected && previousDevices.none { prev ->
                    prev.udid == candidate.udid && prev.isConnected
                }
            }
            if (newlyConnectedPhysical && (currentUpdated == null || !currentUpdated.isConnected)) {
                return best
            }

            return null
        }

        internal fun parseRecentUsage(raw: String?): Map<String, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            val result = LinkedHashMap<String, Long>()
            for (entry in raw.split(';')) {
                val sep = entry.indexOf('=')
                if (sep <= 0 || sep == entry.lastIndex) continue
                val udid = entry.substring(0, sep).trim()
                val timestamp = entry.substring(sep + 1).trim().toLongOrNull() ?: continue
                if (udid.isNotEmpty() && timestamp > 0L) {
                    result[udid] = timestamp
                }
            }
            return result
        }

        internal fun serializeRecentUsage(map: Map<String, Long>, maxEntries: Int = MAX_RECENT_SIMULATORS): String =
            map.entries
                .filter { it.key.isNotBlank() && it.value > 0L }
                .sortedByDescending { it.value }
                .take(maxEntries)
                .joinToString(";") { "${it.key}=${it.value}" }

        /**
         * Extracts a stable USB topology fingerprint from `ioreg -p IOUSB -w0`, ignoring volatile
         * `busy` and `retain` counters so idle ticks do not cause spurious refreshes.
         */
        internal fun extractUsbFingerprint(ioregOutput: String): String =
            ioregOutput.lineSequence()
                .mapNotNull { line ->
                    val match = IOREG_NODE_REGEX.find(line) ?: return@mapNotNull null
                    "${match.groupValues[1]}|${match.groupValues[2]}|${match.groupValues[3]}"
                }
                .sorted()
                .joinToString("\n")

        private fun loadPersistedRecentUsage(): Map<String, Long> {
            if (ApplicationManager.getApplication() == null) return emptyMap()
            val raw = PropertiesComponent.getInstance().getValue(RECENT_SIMULATORS_KEY)
            return parseRecentUsage(raw)
        }

        private fun persistRecentUsage(map: Map<String, Long>) {
            if (ApplicationManager.getApplication() == null) return
            val serialized = serializeRecentUsage(map)
            PropertiesComponent.getInstance().setValue(RECENT_SIMULATORS_KEY, serialized)
        }

        internal fun parseDevicectlJson(json: String): List<AppleDevice> {
            val devicesArray = try {
                JsonParser.parseString(json)
                    .asJsonObject
                    .getAsJsonObject("result")
                    ?.getAsJsonArray("devices")
            } catch (_: Exception) {
                null
            } ?: return emptyList()

            val result = mutableListOf<AppleDevice>()
            for (element in devicesArray) {
                val item = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val props = item.getAsJsonObject("properties")
                val hw = props?.getAsJsonObject("hardware")
                    ?: item.getAsJsonObject("hardwareProperties")
                    ?: continue
                val dev = props?.getAsJsonObject("device")
                    ?: item.getAsJsonObject("deviceProperties")
                    ?: continue
                val conn = props?.getAsJsonObject("connection")
                    ?: item.getAsJsonObject("connectionProperties")
                    ?: JsonObject()

                val reality = hw.get("reality")?.asString.orEmpty()
                if (!reality.equals("physical", ignoreCase = true)) continue

                val rawPlatform = hw.get("platform")?.asString?.trim().orEmpty()
                val platform = when {
                    rawPlatform.equals("iOS", ignoreCase = true) -> "iOS"
                    rawPlatform.equals("iPadOS", ignoreCase = true) -> "iPadOS"
                    else -> continue
                }

                val pairingState = conn.get("pairingState")?.asString?.trim().orEmpty()
                if (pairingState.isNotEmpty() && !pairingState.equals("paired", ignoreCase = true)) continue

                val coreDeviceId = item.get("identifier")?.asString?.trim().orEmpty()
                val udid = hw.get("udid")?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: coreDeviceId
                if (udid.isEmpty()) continue

                val name = dev.get("name")?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val osVersion = dev.get("osVersionNumber")?.asString?.trim().orEmpty()
                val transportType = conn.get("transportType")?.asString?.trim().orEmpty()
                val tunnelState = (conn.get("tunnelState") ?: conn.get("state"))?.asString?.trim().orEmpty()
                val connected = when {
                    tunnelState.equals("connected", ignoreCase = true) ||
                        tunnelState.equals("available", ignoreCase = true) -> true
                    tunnelState.equals("disconnected", ignoreCase = true) ||
                        tunnelState.equals("unavailable", ignoreCase = true) -> false
                    else -> transportType.equals("wired", ignoreCase = true)
                }

                result.add(
                    AppleDevice(
                        kind = Kind.PHYSICAL_DEVICE,
                        udid = udid,
                        coreDeviceId = coreDeviceId,
                        name = name,
                        platform = platform,
                        osVersion = osVersion,
                        state = if (connected) "Connected" else "Disconnected",
                        transportType = transportType
                    )
                )
            }
            return result
        }

        internal fun parseSimctlJson(json: String): List<AppleDevice> {
            val devicesObj = try {
                JsonParser.parseString(json).asJsonObject.getAsJsonObject("devices")
            } catch (_: Exception) {
                null
            } ?: return emptyList()

            val result = mutableListOf<AppleDevice>()
            for ((runtimeKey, arrElement) in devicesObj.entrySet()) {
                val match = RUNTIME_VERSION_REGEX.find(runtimeKey) ?: continue
                val version = match.groupValues[1].replace('-', '.')
                if (!arrElement.isJsonArray) continue
                for (item in arrElement.asJsonArray) {
                    val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val available = obj.get("isAvailable")?.asBoolean ?: false
                    if (!available) continue
                    val udid = obj.get("udid")?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val name = obj.get("name")?.asString?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    val state = obj.get("state")?.asString?.trim()?.ifEmpty { "Shutdown" } ?: "Shutdown"
                    result.add(
                        AppleDevice(
                            kind = Kind.SIMULATOR,
                            udid = udid,
                            coreDeviceId = udid,
                            name = name,
                            platform = "iOS",
                            osVersion = version,
                            state = state
                        )
                    )
                }
            }
            return result
        }

        internal fun mergeAndSortDevices(
            physical: List<AppleDevice>,
            simulators: List<AppleDevice>,
            recentUsedMs: Map<String, Long> = emptyMap()
        ): List<AppleDevice> {
            val (connectedPhysical, disconnectedPhysical) = physical.partition { it.isConnected }
            val sortedConnected = connectedPhysical.sortedWith(
                compareByDescending<AppleDevice> { it.transportType.equals("wired", ignoreCase = true) }
                    .thenComparator { a, b -> compareVersionsDesc(a.osVersion, b.osVersion) }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            val sortedDisconnected = disconnectedPhysical.sortedWith(
                compareBy<AppleDevice, String>(::compareVersionsDesc) { it.osVersion }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            )
            val sortedSims = simulators.sortedWith(
                compareByDescending<AppleDevice> { it.isBooted }
                    .thenByDescending { (recentUsedMs[it.udid] ?: 0L) > 0L }
                    .thenByDescending { recentUsedMs[it.udid] ?: 0L }
                    .thenComparator { a, b -> compareVersionsDesc(a.osVersion, b.osVersion) }
                    .thenBy { if (it.name.startsWith("iPhone")) 0 else 1 }
                    .thenComparator { a, b -> compareSimulatorNamesNewestFirst(a.name, b.name) }
            )
            return (sortedConnected + sortedSims + sortedDisconnected).distinctBy { it.udid }
        }

        /**
         * Sorts simulator names with numeric versions descending and longer/pro variants ahead
         * (e.g. `iPhone 18 Pro Max` > `iPhone 18 Pro` > `iPhone 18` > `iPhone 17` > `iPhone SE`).
         */
        internal fun compareSimulatorNamesNewestFirst(a: String, b: String): Int {
            val tokensA = NAME_TOKEN_REGEX.findAll(a.lowercase(Locale.ROOT)).map { it.value }.toList()
            val tokensB = NAME_TOKEN_REGEX.findAll(b.lowercase(Locale.ROOT)).map { it.value }.toList()
            val minLen = minOf(tokensA.size, tokensB.size)
            for (i in 0 until minLen) {
                val ta = tokensA[i]
                val tb = tokensB[i]
                if (ta == tb) continue
                val na = ta.toLongOrNull()
                val nb = tb.toLongOrNull()
                return when {
                    na != null && nb != null -> nb.compareTo(na)
                    na != null -> -1
                    nb != null -> 1
                    else -> tb.compareTo(ta)
                }
            }
            return tokensB.size.compareTo(tokensA.size)
        }

        private fun compareVersionsDesc(a: String, b: String): Int {
            val partsA = a.split('.').map { it.toIntOrNull() ?: 0 }
            val partsB = b.split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(partsA.size, partsB.size)
            for (i in 0 until maxLen) {
                val va = partsA.getOrElse(i) { 0 }
                val vb = partsB.getOrElse(i) { 0 }
                if (va != vb) return vb.compareTo(va)
            }
            return 0
        }

        private fun runXcrun(timeoutSeconds: Long, vararg args: String): String? =
            runCommand(timeoutSeconds, "/usr/bin/xcrun", *args)

        private fun runCommand(timeoutSeconds: Long, vararg command: String): String? {
            var process: Process? = null
            return try {
                process = ProcessBuilder(command.toList()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                val output = String(process.inputStream.readAllBytes(), StandardCharsets.UTF_8)
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    null
                } else {
                    output
                }
            } catch (_: IOException) {
                null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } finally {
                process?.destroy()
            }
        }
    }
}
