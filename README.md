<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="src/main/resources/META-INF/pluginIcon_dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="src/main/resources/META-INF/pluginIcon.svg">
    <img src="src/main/resources/META-INF/pluginIcon.svg" width="96" height="96" alt="Kift Logo">
  </picture>

  <h1>Kift</h1>

  <p>
    <strong>Kotlin® Multiplatform iOS &amp; Apple Native Development Plugin for Android Studio &amp; IntelliJ IDEA</strong>
  </p>

  <p>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT"></a>
    <img src="https://img.shields.io/badge/IDE-2026.2%E2%80%932026.3-orange.svg" alt="IDE 2026.2-2026.3">
    <img src="https://img.shields.io/badge/Platform-macOS-lightgrey.svg" alt="macOS">
  </p>

  <p>
    <strong>English</strong> · <a href="README.zh-CN.md">中文</a>
  </p>
</div>

<br/>

Powered directly by Xcode's native `sourcekit-lsp` and `lldb-dap`, Kift delivers arbitrary-path multi-workspace mounting, bidirectional Swift / Objective-C ↔ Kotlin navigation, zero-JIT Kotlin/Native debugging with a visual Memory Layout Inspector, an Apple Device Explorer with binary `.plist` preview, an Xcode-style unified iOS Console, and native XCTest / Test Plan execution.

## Screenshots

<table>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/01-apple-workspace-editor.png">
        <img src="docs/images/01-apple-workspace-editor.png" alt="Apple Workspace and Swift Editor"/>
      </a>
      <br/>
      <b>1. Multi-Workspace Mounting &amp; <code>sourcekit-lsp</code></b><br/>
      Mount <code>.xcworkspace</code>, <code>.xcodeproj</code>, and standalone SwiftPM packages side by side while reusing Xcode's shared DerivedData index.
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/03-swift-breakpoint-debug.png">
        <img src="docs/images/03-swift-breakpoint-debug.png" alt="Swift Breakpoint Debugging"/>
      </a>
      <br/>
      <b>2. Native Swift Breakpoint Debugging</b><br/>
      Debug Swift directly via <code>lldb-dap</code> with full call stacks, locals, and bridged Kotlin objects.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/04-kotlin-breakpoint-debug.png">
        <img src="docs/images/04-kotlin-breakpoint-debug.png" alt="Kotlin/Native Breakpoint Debugging"/>
      </a>
      <br/>
      <b>3. Cross-Language Debugging &amp; Zero-JIT Formatter</b><br/>
      Step seamlessly from Swift into Kotlin/Native in the same session with instant zero-JIT variable formatting.
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/02-memory-layout-inspector.png">
        <img src="docs/images/02-memory-layout-inspector.png" alt="Kotlin/Native Memory Layout Inspector"/>
      </a>
      <br/>
      <b>4. Kotlin/Native Memory Layout Inspector</b><br/>
      Inspect byte offsets, alignment padding, GC references, backing-array overhead, and live Objective-C <code>associatedObject_</code> details.
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/05-device-explorer-plist.png">
        <img src="docs/images/05-device-explorer-plist.png" alt="Apple Device Explorer and Binary Plist Preview"/>
      </a>
      <br/>
      <b>5. Apple Device Explorer &amp; Binary <code>.plist</code> Preview</b><br/>
      Browse iOS Simulator &amp; device sandboxes and automatically decode binary <code>.plist</code> files into syntax-highlighted XML.
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/06-xctest-runner-gutter.png">
        <img src="docs/images/06-xctest-runner-gutter.png" alt="XCTest Runner and Gutter Icons"/>
      </a>
      <br/>
      <b>6. Native XCTest Runner &amp; Editor Gutter</b><br/>
      Run XCTest / Swift Testing suites, Test Plans, and individual tests from editor gutter icons with standard IDE test tree integration.
    </td>
  </tr>
</table>

> Click any screenshot to open the full 2× HiDPI image.

## Feature Comparison: Kift vs. Official KMP Plugin

| Capability | Official KMP Plugin | Kift | Key Differences |
| :--- | :---: | :---: | :--- |
| **Swift / ObjC / `.swiftinterface` Intelligence** | `◐` (≤ 2026.2.1)<br>`❌` (≥ 2026.2.2 / 2026.3) | `✅` | Official plugin discontinued Swift IDE support in newer releases; Kift delegates directly to Xcode's `sourcekit-lsp`. |
| **Xcode / SwiftPM Workspace Mounting** | `◐` | `✅` | Official plugin auto-detects a single project under the KMP root; Kift mounts multiple projects from any disk path (including CocoaPods source pods) and toggles them on demand. |
| **Indexing & Disk Footprint** | `◐` (≤ 2026.2.1)<br>`❌` (≥ 2026.2.2 / 2026.3) | `✅` | Reuses Xcode's shared DerivedData index with zero duplicate index caches and one-click shared index builds. |
| **Kotlin ↔ Swift / ObjC Navigation** | `◐` (≤ 2026.2.1)<br>`❌` (≥ 2026.2.2 / 2026.3) | `✅` | Includes direct Kotlin cinterop → ObjC `.h` / Swift `@objc` jumps and symbol-based ObjC `.h` → Kotlin reverse navigation. |
| **Cross-Language Call Hierarchy** | `❌` | `✅` | Inspect Swift and Objective-C callers directly from Kotlin functions. |
| **iOS App Build, Run & Debugging** | `✅` | `✅` | Standalone `lldb-dap` integration with zero proprietary CIDR dependencies, structured build diagnostics, and LLDB console. |
| **Kotlin/Native Variable Formatting** | `◐` | `✅` | Bundled zero-JIT cached formatter delivers instant expansion aligned with Swift's presentation. |
| **Kotlin/Native Memory Layout Inspector** | `❌` | `✅` | Visual byte-offset bar, padding holes, GC refs, backing-array stats, live Objective-C `associatedObject_`, and double-click drill-down. |
| **Apple Device Explorer & Binary `.plist`** | `❌` | `✅` | Browse Simulator and device app sandboxes, upload/download/delete files, auto-decode binary `.plist`, and trigger Simulator quick actions. |
| **Xcode-Style Unified iOS Console** | `❌` | `✅` | Shared across Run/Debug with live metadata toggles, include/`-exclude` filtering, Simulator `os.Logger` streaming with `NSLog` deduplication, and clickable `file:line` links. |
| **Native XCTest Runner & Gutter Icons** | `✅` | `✅` | Runs `xcodebuild test` with standard IDE test tree, XCTest / Swift Testing support, Xcode Test Plans, and per-test gutter execution. |
| **Compose `commonMain` Previews / Hot Reload / Resources** | `✅` | `❌` | Compose UI tooling; complementary to Kift's iOS & native workflow. |

## Build & Verification

```bash
./gradlew test                   # Run JUnit 4 unit tests & sourcekit-lsp integration tests
./gradlew buildPlugin            # Build build/distributions/kift-<version>.zip
./gradlew verifyPlugin           # Run IntelliJ Plugin Verifier
./gradlew runIde                 # Launch a sandbox IDE with Kift installed
./gradlew testNativeE2E          # Tier 1: Real Xcode / Simulator / lldb-dap / sourcekit-lsp E2E against sample/
python3 scripts/kift_e2e.py all  # Full 3-tier automated verification (unit + native toolchain + real Android Studio sandbox)
```

- **Showcase Sample Project**: Open [`sample/`](sample/) in Android Studio to try every Kift feature end-to-end (see [`sample/README.md`](sample/README.md)).
- **Automated E2E Verification Guide**: See [`docs/E2E_VERIFICATION.md`](docs/E2E_VERIFICATION.md).

## License

Licensed under the [MIT License](LICENSE).

> Disclaimer: Kift is an independent third-party plugin and is not affiliated with, endorsed by, or sponsored by JetBrains, the Kotlin Foundation, or Apple Inc. Kotlin® is a registered trademark of the Kotlin Foundation. Xcode®, Swift®, and iOS® are trademarks of Apple Inc.
