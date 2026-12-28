@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.bennyhuo.kift.sample

import com.bennyhuo.kift.sample.nativebridge.KiftTelemetryBridge
import com.bennyhuo.kift.sample.nativebridge.KiftTelemetryObserverProtocol
import com.bennyhuo.kift.sample.nativebridge.kift_monotonic_millis
import platform.darwin.NSObject

/**
 * Demonstrates Kotlin/Native cinterop calling directly into local Objective-C headers
 * (`KiftTelemetryBridge.h`) so Kift's direct cinterop navigation (Kotlin -> ObjC `.h`)
 * and reverse navigation (ObjC `.h` -> Kotlin) can be exercised end-to-end.
 */
class KotlinTelemetryDelegate : NSObject(), KiftTelemetryObserverProtocol {
    var lastEvent: String = ""
        private set

    override fun telemetryBridgeDidRecordEvent(eventName: String, durationMs: Long) {
        lastEvent = "$eventName (${durationMs}ms)"
    }
}

class NativeTelemetrySession {
    private val bridge = KiftTelemetryBridge.sharedBridge()
    private val delegate = KotlinTelemetryDelegate()

    init {
        bridge.observer = delegate
    }

    fun recordLaunchCheckpoint(label: String): Long {
        val nowMs = kift_monotonic_millis()
        bridge.recordCheckpointWithLabel(label, timestampMs = nowMs)
        return nowMs
    }

    fun lastRecordedEvent(): String = delegate.lastEvent
}
