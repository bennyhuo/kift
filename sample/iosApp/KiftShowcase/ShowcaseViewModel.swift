import Foundation
import KiftShared
import os

@MainActor
final class ShowcaseViewModel: ObservableObject {
    private static let lifecycleLogger = Logger(
        subsystem: "com.bennyhuo.kift.showcase",
        category: "Lifecycle"
    )
    private static let bridgeLogger = Logger(
        subsystem: "com.bennyhuo.kift.showcase",
        category: "Bridge"
    )

    @Published var snapshot: DiagnosticSnapshot
    @Published var selectedCategory: String = "All"
    @Published var summaryLine: String = ""
    @Published var lastProbeResult: String = ""
    @Published var lastTelemetryEvent: String = ""
    @Published var lastDeepLink: String = "None"
    @Published var sandboxSyncedAt: String = "Not synced"

    private let telemetrySession = NativeTelemetrySession()

    init() {
        let initial = ShowcaseEngineKt.createDefaultSnapshot()
        self.snapshot = initial
        self.summaryLine = ShowcaseEngineKt.formatSummary(snapshot: initial)
        bootstrapOnLaunch()
    }

    var categories: [String] {
        ["All", "Editor", "Bridge", "Debugger", "Tools"]
    }

    var visibleHighlights: [FeatureHighlight] {
        let filter = selectedCategory == "All" ? "" : selectedCategory
        return ShowcaseEngineKt.evaluateDiagnostics(snapshot: snapshot, categoryFilter: filter)
    }

    var sortedMetrics: [(key: String, value: String)] {
        snapshot.metrics
            .compactMap { entry -> (String, String)? in
                guard let k = entry.key as? String, let v = entry.value as? String else { return nil }
                return (k, v)
            }
            .sorted { $0.0 < $1.0 }
    }

    func bootstrapOnLaunch() {
        syncSandboxFiles()
        emitStructuredLogs()
        let ts = telemetrySession.recordLaunchCheckpoint(label: "app_launch")
        lastTelemetryEvent = "\(telemetrySession.lastRecordedEvent()) @ \(ts)ms"
        runDebugProbe()
    }

    func runDebugProbe() {
        let objcSummary = ObjCSnapshotFormatter.formatDefaultKotlinSummary()
        let currentSnapshot = snapshot
        let result = ShowcaseEngineKt.inspectLiveSnapshot(snapshot: currentSnapshot) // KIFT_BREAKPOINT_SWIFT
        lastProbeResult = result
        Self.bridgeLogger.info("Debug probe finished: \(result, privacy: .public) | ObjC=\(objcSummary, privacy: .public)")
    }

    func emitStructuredLogs() {
        Self.lifecycleLogger.info("KiftShowcase ready: \(self.summaryLine, privacy: .public)")
        Self.bridgeLogger.debug("Loaded \(self.snapshot.highlights.count) KMP highlights and \(self.snapshot.metrics.count) metrics")
        Self.bridgeLogger.notice("Structured OSLog stream active for com.bennyhuo.kift.showcase")
        NSLog("[I] <ShowcaseViewModel.swift:71::emitStructuredLogs> KiftShowcase NSLog mirror line")
        print("[ShowcaseViewModel.swift:72] Stdout source link check: verified=\(snapshot.verifiedCount())")
    }

    func syncSandboxFiles() {
        let fm = FileManager.default
        guard let docsDir = fm.urls(for: .documentDirectory, in: .userDomainMask).first,
              let cachesDir = fm.urls(for: .cachesDirectory, in: .userDomainMask).first else {
            return
        }

        let configPlist: [String: Any] = [
            "appName": "KiftShowcase",
            "buildNumber": Int(snapshot.buildNumber),
            "stage": snapshot.stage.name,
            "zeroJitFormatter": true,
            "categories": categories,
            "metrics": Dictionary(uniqueKeysWithValues: sortedMetrics)
        ]

        if let binaryData = try? PropertyListSerialization.data(
            fromPropertyList: configPlist,
            format: .binary,
            options: 0
        ) {
            try? binaryData.write(to: docsDir.appendingPathComponent("showcase-config.plist"), options: .atomic)
        }

        let sessionPlist: [String: Any] = [
            "lastSummary": summaryLine,
            "verifiedCount": Int(snapshot.verifiedCount()),
            "averageLatencyMs": Int(snapshot.averageLatencyMs())
        ]
        if let cacheData = try? PropertyListSerialization.data(
            fromPropertyList: sessionPlist,
            format: .binary,
            options: 0
        ) {
            try? cacheData.write(to: cachesDir.appendingPathComponent("session-state.plist"), options: .atomic)
        }

        let jsonSummary = """
        {
          "title": "\(snapshot.title)",
          "buildNumber": \(snapshot.buildNumber),
          "verifiedCount": \(snapshot.verifiedCount()),
          "averageLatencyMs": \(snapshot.averageLatencyMs())
        }
        """
        try? jsonSummary.data(using: .utf8)?.write(
            to: docsDir.appendingPathComponent("telemetry-summary.json"),
            options: .atomic
        )

        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        sandboxSyncedAt = formatter.string(from: Date())
    }

    func handleDeepLink(_ url: URL) {
        lastDeepLink = url.absoluteString
        Self.lifecycleLogger.notice("Received deep link: \(url.absoluteString, privacy: .public)")
    }
}
