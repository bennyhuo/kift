# KiftShowcase Sample Project

Self-contained Kotlin Multiplatform + iOS Showcase project demonstrating every feature of **Kift** and serving as the deterministic target for automated E2E verification and plugin screenshots.

## Structure

- `shared/` — Kotlin Multiplatform module exporting `KiftShared.framework` (with `DiagnosticSnapshot`, `FeatureHighlight`, `ShowcaseEngine.kt`) plus an Objective-C `cinterop` binding (`KiftNativeBridge.def`) to `iosApp/NativeBridge/KiftTelemetryBridge.h`.
- `iosApp/KiftShowcase.xcworkspace` — SwiftUI + Objective-C hybrid iOS app (`KiftShowcase`) and test suite (`KiftShowcaseTests`) with XCTest, Swift Testing (`@Suite`/`@Test`), Objective-C `XCTestCase`, and two Xcode Test Plans (`AllTests`, `SmokeTests`).
- `applePackages/KiftDesignKit/Package.swift` — Standalone SwiftPM package for demonstrating multi-workspace mounting alongside `.xcworkspace`.

## Manual Walkthrough (for Experience & Screenshots)

1. Open `sample/` in Android Studio with **Kift** installed.
2. Mount `iosApp/KiftShowcase.xcworkspace` (and optionally `applePackages/KiftDesignKit/Package.swift`) in the **Apple Workspace** tool window.
3. Click **Build Xcode Index** or run the synced `KiftShowcase` configuration on an iOS Simulator.
4. Try each showcase scenario:
   - **Swift / ObjC Intelligence & Cross-Language Bridge**: Cmd-click `ShowcaseEngineKt.formatSummary` from `ShowcaseViewModel.swift` or `ObjCSnapshotFormatter.m`, check **Call Hierarchy** on `formatSummary` in `ShowcaseEngine.kt`, or right-click `DiagnosticSnapshot` → **Preview Exported ObjC / Swift API (Kift)**.
   - **cinterop Direct & Reverse Jump**: Cmd-click `KiftTelemetryBridge` in `IosTelemetryBridge.kt` → jumps directly to `KiftTelemetryBridge.h`, and Cmd-click `KiftTelemetryBridge` in `KiftTelemetryBridge.h` → jumps back to Kotlin.
   - **Zero-JIT Debugger & Memory Layout Inspector**: Place a breakpoint on the `KIFT_BREAKPOINT_KOTLIN` line in `ShowcaseEngine.kt` and debug `KiftShowcase`; right-click `snapshot` in Variables → **Inspect Kotlin/Native Memory Layout…** to see alignment padding, GC reference drill-down, `ArrayList` backing-array overhead, and live Objective-C `associatedObject_`.
   - **Unified iOS Console**: Run or tap **Emit OSLog & NSLog Telemetry** to test metadata toggles, `-exclude` filtering, OSLog subsystem/category display, NSLog deduplication, and clickable `ShowcaseViewModel.swift:72` links.
   - **Apple Device Explorer & Binary Plist Preview**: Open **Apple Device Explorer**, expand `KiftShowcase → Documents`, and double-click `showcase-config.plist` to view automatic XML decoding.
   - **XCTest & Swift Testing Gutter**: Open `ShowcaseEngineTests.swift`, `SwiftTestingShowcaseTests.swift`, or `ObjCBridgeTests.m` and click the green gutter icon to run individual tests or switch between `AllTests` and `SmokeTests` Test Plans.
