#!/usr/bin/env python3
"""
Unified AI & Developer End-to-End Verification Runner for Kift.

Modes:
  ./scripts/kift_e2e.py unit      # Unit tests + IntelliJ Plugin Verifier
  ./scripts/kift_e2e.py native    # Tier 1: Real Xcode + Simulator + lldb-dap + sourcekit-lsp E2E
  ./scripts/kift_e2e.py ide       # Tier 2: Real Android Studio Sandbox + ide-driver + HiDPI screenshots
  ./scripts/kift_e2e.py all       # Full pipeline: unit + native + ide
"""

from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional

REPO_ROOT = Path(__file__).resolve().parent.parent
ARTIFACTS_DIR = REPO_ROOT / "build" / "e2e-artifacts"
SCREENSHOTS_DIR = ARTIFACTS_DIR / "screenshots"


def detect_java_home() -> str:
    env_home = os.environ.get("JAVA_HOME", "").strip()
    if env_home and (Path(env_home) / "bin" / "java").is_file():
        return env_home
    home = Path.home()
    candidates = [
        home / "Applications" / "Android Studio.app" / "Contents" / "jbr" / "Contents" / "Home",
        Path("/Applications/Android Studio.app/Contents/jbr/Contents/Home"),
        home / "Applications" / "Android Studio Rabbit 3 2026.2.3.app" / "Contents" / "jbr" / "Contents" / "Home",
        home / "Applications" / "IntelliJ IDEA.app" / "Contents" / "jbr" / "Contents" / "Home",
    ]
    for cand in candidates:
        if (cand / "bin" / "java").is_file():
            return str(cand)
    raise RuntimeError("Could not locate JDK / Android Studio JBR. Set JAVA_HOME explicitly.")


def detect_android_sdk() -> Optional[str]:
    for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(key, "").strip()
        if val and Path(val).is_dir():
            return val
    default_sdk = Path.home() / "Library" / "Android" / "sdk"
    if default_sdk.is_dir():
        return str(default_sdk)
    return None


def gradle_env() -> Dict[str, str]:
    env = os.environ.copy()
    env["JAVA_HOME"] = detect_java_home()
    sdk = detect_android_sdk()
    if sdk:
        env.setdefault("ANDROID_HOME", sdk)
        env.setdefault("ANDROID_SDK_ROOT", sdk)
    return env


def run_gradle(tasks: List[str]) -> None:
    cmd = ["./gradlew", *tasks, "--console=plain"]
    print(f"[kift-e2e] Running: {' '.join(cmd)}")
    proc = subprocess.run(cmd, cwd=REPO_ROOT, env=gradle_env())
    if proc.returncode != 0:
        raise RuntimeError(f"Gradle tasks failed (exit {proc.returncode}): {' '.join(tasks)}")


class IdeAgentClient:
    def __init__(self, port: int, token: str):
        self.base_url = f"http://127.0.0.1:{port}"
        self.token = token

    def call(self, endpoint: str, payload: Optional[Dict[str, Any]] = None, timeout: int = 120) -> Dict[str, Any]:
        data = json.dumps(payload or {}).encode("utf-8")
        req = urllib.request.Request(
            f"{self.base_url}{endpoint}",
            data=data,
            headers={
                "Content-Type": "application/json",
                "X-Kift-Token": self.token,
            },
            method="POST" if payload is not None else "GET",
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                parsed = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            body = exc.read().decode("utf-8", errors="replace")
            raise RuntimeError(f"IDE Agent HTTP {exc.code} on {endpoint}: {body}") from exc
        if not parsed.get("ok"):
            raise RuntimeError(f"IDE Agent error on {endpoint}: {parsed.get('error')}\n{parsed.get('trace', '')}")
        return parsed.get("data", {})


def wait_for(desc: str, timeout_sec: float, interval_sec: float, fn):
    deadline = time.time() + timeout_sec
    last_err = None
    while time.time() < deadline:
        try:
            val = fn()
            if val:
                return val
        except Exception as exc:
            last_err = exc
        time.sleep(interval_sec)
    extra = f" (last error: {last_err})" if last_err else ""
    raise TimeoutError(f"Timed out after {timeout_sec:.0f}s waiting for {desc}{extra}")


def assert_true(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def run_ide_e2e(project_path: Path, scenarios: List[str], keep_open: bool, startup_timeout: int) -> Dict[str, Any]:
    ARTIFACTS_DIR.mkdir(parents=True, exist_ok=True)
    SCREENSHOTS_DIR.mkdir(parents=True, exist_ok=True)
    ready_file = ARTIFACTS_DIR / "ide-ready.json"
    if ready_file.exists():
        # Clean up any leftover sandbox IDE process from an aborted prior run.
        try:
            prev = json.loads(ready_file.read_text(encoding="utf-8"))
            prev_pid = int(prev.get("pid") or 0)
            if prev_pid > 0:
                os.kill(prev_pid, signal.SIGTERM)
                time.sleep(1.0)
        except Exception:
            pass
        ready_file.unlink()
    ide_log = ARTIFACTS_DIR / "ide-run.log"

    # Ensure local.properties has sdk.dir so Android Studio Gradle sync succeeds without SDK modal prompts.
    sdk = detect_android_sdk()
    local_props = project_path / "local.properties"
    if sdk and not local_props.exists() and (project_path / "settings.gradle.kts").is_file():
        local_props.write_text(f"sdk.dir={sdk}\n", encoding="utf-8")

    # Ensure plugin & ide-driver are built cleanly first so IDE launch timeout measures only IDE startup.
    run_gradle([":ide-driver:jar"])

    cmd = [
        "./gradlew",
        "runIdeE2E",
        f"-PkiftE2EReadyFile={ready_file}",
        f"-PkiftE2EProject={project_path}",
        "--console=plain",
    ]
    print(f"[kift-e2e] Launching sandbox Android Studio on {project_path}...")
    log_fp = ide_log.open("w", encoding="utf-8")
    ide_proc = subprocess.Popen(
        cmd,
        cwd=REPO_ROOT,
        env=gradle_env(),
        stdout=log_fp,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )

    report: Dict[str, Any] = {
        "project": str(project_path),
        "scenarios": {},
        "screenshots": [],
        "errors": [],
    }
    client: Optional[IdeAgentClient] = None
    ide_jvm_pid: Optional[int] = None
    try:
        def check_ready():
            if ide_proc.poll() is not None:
                raise RuntimeError(f"Sandbox IDE exited early with code {ide_proc.returncode}. See {ide_log}")
            if not ready_file.is_file():
                return None
            return json.loads(ready_file.read_text(encoding="utf-8"))

        ready = wait_for("sandbox IDE driver ready file", startup_timeout, 1.0, check_ready)
        ide_jvm_pid = int(ready.get("pid") or 0) or None
        client = IdeAgentClient(port=int(ready["port"]), token=ready["token"])
        report["ideVersion"] = ready.get("ideVersion")
        report["ideBuild"] = ready.get("build")
        print(f"[kift-e2e] Connected to {ready.get('ideVersion')} ({ready.get('build')}) on port {ready['port']}")

        # Wait for project open, Gradle sync finished, and smart mode (indexing finished),
        # auto-dismissing Android Studio first-run modal dialogs (e.g. StartupSignInDialog).
        # Give AndroidGradleProjectStartupActivity a brief window (~10s) to kick off sync if needed.
        start_wait_ts = time.time()
        saw_sync_or_shared = False

        def check_project_smart():
            nonlocal saw_sync_or_shared
            dismissed = client.call("/ui/dismissModals", {}).get("dismissed") or []
            if dismissed:
                print(f"[kift-e2e] Dismissed startup modal dialog(s): {dismissed}")
            health = client.call("/health")
            projects = health.get("projects") or []
            if not projects:
                return None
            p0 = projects[0]
            modules = p0.get("modules") or []
            has_shared = any("shared" in m.lower() for m in modules)
            syncing = bool(p0.get("gradleSyncing", False))
            if syncing or has_shared:
                saw_sync_or_shared = True
            if syncing or p0.get("dumb", True):
                return None
            # On first boot, AndroidGradleProjectStartupActivity starts sync ~5-8s after project open.
            if not saw_sync_or_shared and (time.time() - start_wait_ts) < 12.0:
                return None
            if (p0.get("moduleCount") or 0) <= 0:
                return None
            return health

        health = wait_for("IDE project open, Gradle sync, and indexing complete", 300, 2.0, check_project_smart)
        p0 = health["projects"][0]
        print(f"[kift-e2e] Project ready in smart mode: {p0['name']} ({p0.get('moduleCount')} modules)")
        client.call("/errors/clear", {})

        is_sample = project_path.resolve() == (REPO_ROOT / "sample").resolve()
        ws_entry = project_path / "iosApp" / "KiftShowcase.xcworkspace"
        spm_entry = project_path / "applePackages" / "KiftDesignKit" / "Package.swift"
        swift_vm = project_path / "iosApp" / "KiftShowcase" / "ShowcaseViewModel.swift"
        objc_fmt = project_path / "iosApp" / "NativeBridge" / "ObjCSnapshotFormatter.m"
        objc_hdr = project_path / "iosApp" / "NativeBridge" / "KiftTelemetryBridge.h"
        kt_engine = project_path / "shared" / "src" / "commonMain" / "kotlin" / "com" / "bennyhuo" / "kift" / "sample" / "ShowcaseEngine.kt"
        kt_models = project_path / "shared" / "src" / "commonMain" / "kotlin" / "com" / "bennyhuo" / "kift" / "sample" / "ReleaseModels.kt"
        kt_ios_bridge = project_path / "shared" / "src" / "iosMain" / "kotlin" / "com" / "bennyhuo" / "kift" / "sample" / "IosTelemetryBridge.kt"
        test_swift = project_path / "iosApp" / "KiftShowcaseTests" / "ShowcaseEngineTests.swift"
        test_swift_testing = project_path / "iosApp" / "KiftShowcaseTests" / "SwiftTestingShowcaseTests.swift"
        test_objc = project_path / "iosApp" / "KiftShowcaseTests" / "ObjCBridgeTests.m"

        def want(name: str) -> bool:
            return "all" in scenarios or name in scenarios

        def capture(target: str, filename: str, delay_ms: int = 400) -> Dict[str, Any]:
            out = SCREENSHOTS_DIR / filename
            res = client.call("/ui/capture", {"target": target, "outputPath": str(out), "scale": 2, "delayMs": delay_ms})
            report["screenshots"].append(res)
            print(f"[kift-e2e] Captured {target} -> {out.name} ({res['width']}x{res['height']})")
            return res

        # S1: Multi-workspace import & run config sync
        if want("workspace") and is_sample:
            print("[kift-e2e] [S1] Importing multi-workspace (xcworkspace + SwiftPM)...")
            client.call("/workspace/import", {"path": str(ws_entry)})

            def first_ws_loaded():
                st = client.call("/workspace/state", {})
                active = [w for w in st.get("workspaces", []) if w.get("active") and w.get("displayName") == "KiftShowcase" and w.get("kind")]
                return st if active else None

            wait_for("KiftShowcase xcworkspace loaded", 60, 1.0, first_ws_loaded)
            client.call("/workspace/import", {"path": str(spm_entry)})

            def ws_loaded():
                st = client.call("/workspace/state", {})
                active = [w for w in st.get("workspaces", []) if w.get("active") and w.get("kind")]
                return st if len(active) >= 2 else None

            ws_state = wait_for("both Apple workspaces loaded", 60, 1.0, ws_loaded)
            ws_names = {w["displayName"] for w in ws_state["workspaces"]}
            assert_true("KiftShowcase" in ws_names and "KiftDesignKit" in ws_names, f"Missing workspaces: {ws_names}")

            def configs_synced():
                rc = client.call("/run/configs", {})
                names = [c["name"] for c in rc.get("configurations", [])]
                has_app = any(c["typeId"] == "KiftXcodeAppRunConfiguration" for c in rc.get("configurations", []))
                has_test = any(c["typeId"] == "KiftXcodeTestRunConfiguration" for c in rc.get("configurations", []))
                return rc if (has_app and has_test) else None

            run_configs = wait_for("Xcode App & Test run configurations synced", 45, 1.5, configs_synced)
            client.call("/editor/open", {"path": str(swift_vm), "line": 27, "column": 1})
            client.call("/ui/prepareCapture", {
                "width": 1440,
                "height": 900,
                "expandToolWindow": "Apple Workspace",
                "maxDepth": 3,
                "hideToolWindows": ["Project", "Debug", "Run", "Apple Device Explorer"],
            })
            capture("ideFrame", "01-apple-workspace-editor.png", delay_ms=800)
            report["scenarios"]["workspace"] = {
                "status": "PASS",
                "workspaces": [w["displayName"] for w in ws_state["workspaces"]],
                "runConfigCount": len(run_configs["configurations"]),
                "deviceCount": len(run_configs["devices"]),
            }
            print("[kift-e2e] [S1] PASS")

        # S2: Live sourcekit-lsp + Bidirectional KMP Bridge + Exported API Preview
        if want("bridge") and is_sample:
            print("[kift-e2e] [S2] Verifying live sourcekit-lsp & KMP Bridge navigation...")
            opened = client.call("/editor/open", {"path": str(swift_vm), "line": 28, "column": 35})
            print(f"[kift-e2e] [S2] Opened Swift file: {opened}")

            def lsp_running():
                h = client.call("/health")
                p0 = h["projects"][0]
                srvs = p0.get("lspServers", [])
                if any(s.get("state") == "Running" for s in srvs):
                    return srvs
                raise RuntimeError(f"lspServers={srvs}, lspError={p0.get('lspError')}")

            wait_for("sourcekit-lsp Running inside IDE", 45, 1.5, lsp_running)

            # Swift -> Kotlin gotoDeclaration
            def swift_to_kt():
                res = client.call("/editor/gotoDeclaration", {"path": str(swift_vm), "needle": "formatSummary"})
                targets = res.get("targets", [])
                if any((t.get("file") or "").endswith("ShowcaseEngine.kt") for t in targets):
                    return res
                raise RuntimeError(f"targets={targets}")

            s2k = wait_for("Swift -> Kotlin gotoDeclaration (formatSummary)", 45, 2.0, swift_to_kt)

            # ObjC -> Kotlin gotoDeclaration
            client.call("/editor/open", {"path": str(objc_fmt), "line": 7, "column": 40})
            def objc_to_kt():
                res = client.call("/editor/gotoDeclaration", {"path": str(objc_fmt), "needle": "createDefaultSnapshot"})
                targets = res.get("targets", [])
                if any((t.get("file") or "").endswith("ShowcaseEngine.kt") for t in targets):
                    return res
                raise RuntimeError(f"targets={targets}")

            o2k = wait_for("ObjC -> Kotlin gotoDeclaration (createDefaultSnapshot)", 30, 2.0, objc_to_kt)

            # Kotlin cinterop -> ObjC header (.h)
            def kt_to_objc_hdr():
                res = client.call("/editor/gotoDeclaration", {"path": str(kt_ios_bridge), "needle": "KiftTelemetryBridge", "occurrence": 3})
                targets = res.get("targets", [])
                if any((t.get("file") or "").endswith("KiftTelemetryBridge.h") for t in targets):
                    return res
                raise RuntimeError(f"targets={targets}")

            k2h = wait_for("Kotlin cinterop -> ObjC header (KiftTelemetryBridge.h)", 30, 2.0, kt_to_objc_hdr)

            # ObjC header (.h) -> Kotlin reverse navigation
            client.call("/editor/open", {"path": str(objc_hdr), "line": 8, "column": 15})
            def objc_hdr_to_kt():
                res = client.call("/editor/gotoDeclaration", {"path": str(objc_hdr), "needle": "KiftTelemetryObserver"})
                targets = res.get("targets", [])
                if any((t.get("file") or "").endswith("IosTelemetryBridge.kt") for t in targets):
                    return res
                raise RuntimeError(f"targets={targets}, providerErrors={res.get('providerErrors')}")

            h2k = wait_for("ObjC header -> Kotlin reverse navigation (IosTelemetryBridge.kt)", 30, 2.0, objc_hdr_to_kt)

            # Exported ObjC / Swift API preview from Kotlin
            api_preview = client.call("/editor/previewExportedApi", {"path": str(kt_models), "needle": "DiagnosticSnapshot"})
            assert_true(api_preview.get("matched") is True, f"Exported API preview did not match: {api_preview}")
            assert_true("DiagnosticSnapshot" in (api_preview.get("objcSnippet") or ""), f"Unexpected snippet: {api_preview}")

            # Cross-language Call Hierarchy on Kotlin `formatSummary`
            hierarchy = client.call("/editor/callHierarchy", {"path": str(kt_engine), "needle": "fun formatSummary"})
            assert_true(hierarchy.get("target") is not None, f"Call hierarchy target missing: {hierarchy}")

            report["scenarios"]["bridge"] = {
                "status": "PASS",
                "swiftToKotlinTargets": [t.get("file") for t in s2k["targets"]],
                "objcToKotlinTargets": [t.get("file") for t in o2k["targets"]],
                "kotlinCinteropToHeaderTargets": [t.get("file") for t in k2h["targets"]],
                "headerReverseToKotlinTargets": [t.get("file") for t in h2k["targets"]],
                "exportedApiFramework": api_preview.get("frameworkName"),
                "callHierarchyCallers": len(hierarchy.get("callers", [])),
            }
            print("[kift-e2e] [S2] PASS")

        # S3: XCTest & Swift Testing Editor Gutter Line Markers
        if want("gutter") and is_sample:
            print("[kift-e2e] [S3] Verifying XCTest / Swift Testing / ObjC Gutter line markers...")
            m_swift = client.call("/editor/lineMarkers", {"path": str(test_swift)})
            m_st = client.call("/editor/lineMarkers", {"path": str(test_swift_testing)})
            m_objc = client.call("/editor/lineMarkers", {"path": str(test_objc)})
            swift_lines = [m["line"] for m in m_swift["markers"]]
            st_lines = [m["line"] for m in m_st["markers"]]
            objc_lines = [m["line"] for m in m_objc["markers"]]
            assert_true(len(swift_lines) >= 4 and len(set(swift_lines)) == len(swift_lines) and all(l > 1 for l in swift_lines),
                        f"Expected >=4 distinct Swift XCTest marker lines > 1, got {m_swift}")
            assert_true(len(st_lines) >= 3 and len(set(st_lines)) == len(st_lines) and all(l > 1 for l in st_lines),
                        f"Expected >=3 distinct Swift Testing marker lines > 1, got {m_st}")
            assert_true(len(objc_lines) >= 2 and len(set(objc_lines)) == len(objc_lines) and all(l > 1 for l in objc_lines),
                        f"Expected >=2 distinct ObjC XCTest marker lines > 1, got {m_objc}")
            report["scenarios"]["gutter"] = {
                "status": "PASS",
                "swiftXcTestMarkerLines": swift_lines,
                "swiftTestingMarkerLines": st_lines,
                "objcXcTestMarkerLines": objc_lines,
            }
            print("[kift-e2e] [S3] PASS")

        # S4: Real lldb-dap Debug Session (Swift Breakpoint -> Resume -> Kotlin Breakpoint + Memory Layout Dialog)
        if want("debug") and is_sample:
            print("[kift-e2e] [S4] Running real lldb-dap Debug session (Swift + Kotlin breakpoints & Memory Layout)...")
            client.call("/debug/breakpoint", {"action": "clearAll"})
            swift_bp = client.call("/debug/breakpoint", {"path": str(swift_vm), "needle": "KIFT_BREAKPOINT_SWIFT"})
            assert_true(
                "AppleLineBreakpointType" in (swift_bp.get("breakpointType") or ""),
                f"Expected AppleLineBreakpointType for Swift breakpoint, got: {swift_bp}",
            )
            client.call("/debug/breakpoint", {"path": str(kt_engine), "needle": "KIFT_BREAKPOINT_KOTLIN"})
            client.call("/editor/open", {"path": str(swift_vm), "line": 62, "column": 1})
            client.call("/debug/start", {"configName": "KiftShowcase"})

            # Phase A: Pause at Swift breakpoint in ShowcaseViewModel.swift
            def paused_in_swift():
                st = client.call("/debug/state", {})
                if st.get("active") and st.get("paused") and (st.get("file") or "").endswith("ShowcaseViewModel.swift"):
                    return st
                return None

            swift_dbg = wait_for("lldb-dap breakpoint hit in ShowcaseViewModel.swift", 180, 2.0, paused_in_swift)
            swift_vars = {v["name"]: v for v in swift_dbg.get("variables", [])}
            assert_true(
                any(k in swift_vars for k in ("objcSummary", "currentSnapshot", "self")),
                f"Expected Swift frame variables (objcSummary/currentSnapshot/self), got: {swift_vars}",
            )
            client.call("/ui/prepareCapture", {
                "width": 1440,
                "height": 900,
                "expandToolWindow": "Debug",
                "expandNames": ["currentSnapshot"],
                "hideToolWindows": ["Project", "Apple Workspace", "Apple Device Explorer"],
            })
            capture("ideFrame", "03-swift-breakpoint-debug.png", delay_ms=800)
            print(f"[kift-e2e] [S4] Swift breakpoint verified at line {swift_dbg.get('line')} ({len(swift_vars)} vars)")

            # Phase B: Resume from Swift straight into Kotlin breakpoint in ShowcaseEngine.kt
            client.call("/debug/resume", {})

            def paused_in_kotlin():
                st = client.call("/debug/state", {})
                if st.get("active") and st.get("paused") and (st.get("file") or "").endswith("ShowcaseEngine.kt"):
                    return st
                return None

            dbg = wait_for("lldb-dap breakpoint hit in ShowcaseEngine.kt after Swift resume", 60, 1.5, paused_in_kotlin)
            vars_by_name = {v["name"]: v for v in dbg.get("variables", [])}
            assert_true("snapshot" in vars_by_name, f"Missing `snapshot` variable in debugger: {vars_by_name}")
            assert_true("highlights" in vars_by_name, f"Missing `highlights` variable: {vars_by_name}")

            layout = client.call("/debug/memoryLayout", {"expression": "snapshot", "openDialog": True})
            assert_true(layout.get("qualifiedName") == "com.bennyhuo.kift.sample.DiagnosticSnapshot", f"Unexpected layout: {layout}")
            assert_true((layout.get("paddingSize") or 0) > 0, f"Expected padding > 0: {layout}")
            assert_true(layout.get("associatedObjC") is not None, f"Expected live ObjC associatedObject_: {layout}")

            capture("activeDialog", "02-memory-layout-inspector.png", delay_ms=1200)
            client.call("/ui/closeDialog", {})
            client.call("/ui/prepareCapture", {
                "width": 1440,
                "height": 900,
                "expandToolWindow": "Debug",
                "maxDepth": 2,
                "hideToolWindows": ["Project", "Apple Workspace", "Apple Device Explorer"],
            })
            capture("ideFrame", "04-kotlin-breakpoint-debug.png", delay_ms=800)
            client.call("/debug/stop", {})

            report["scenarios"]["debug"] = {
                "status": "PASS",
                "swiftPausedFile": swift_dbg.get("file"),
                "swiftPausedLine": swift_dbg.get("line"),
                "swiftVariableCount": len(swift_vars),
                "kotlinPausedFile": dbg.get("file"),
                "kotlinPausedLine": dbg.get("line"),
                "kotlinVariableCount": len(vars_by_name),
                "layoutTotalBytes": layout.get("totalSize"),
                "layoutPaddingBytes": layout.get("paddingSize"),
                "associatedObjC": layout.get("associatedObjC"),
            }
            print("[kift-e2e] [S4] PASS")

        # S5: Apple Device Explorer & Binary Plist Editor
        if want("explorer") and is_sample:
            print("[kift-e2e] [S5] Verifying Apple Device Explorer & Binary Plist Editor...")
            exp = client.call("/explorer/state", {})
            assert_true(
                any(a["bundleId"] == "com.bennyhuo.kift.showcase" for a in exp.get("apps", [])),
                f"KiftShowcase app missing in Device Explorer: {exp}",
            )
            plist = client.call(
                "/explorer/openPlist",
                {"bundleId": "com.bennyhuo.kift.showcase", "relativePath": "Documents/showcase-config.plist"},
            )
            assert_true(plist.get("isBinaryPlist") is True, f"Expected binary plist: {plist}")
            assert_true(
                any("BinaryPlist" in c for c in plist.get("editorClasses", [])),
                f"Expected BinaryPlistFileEditorProvider editor, got: {plist.get('editorClasses')}",
            )
            assert_true("KiftShowcase" in (plist.get("decodedXmlSnippet") or ""), f"Decoded XML missing appName: {plist}")
            client.call("/ui/prepareCapture", {
                "width": 1440,
                "height": 900,
                "expandToolWindow": "Apple Device Explorer",
                "maxDepth": 2,
                "hideToolWindows": ["Project", "Debug", "Run", "Apple Workspace"],
            })
            time.sleep(1.0)
            # Second expand pass after async sandbox folder children load.
            client.call("/ui/prepareCapture", {"expandToolWindow": "Apple Device Explorer", "maxDepth": 3})
            capture("ideFrame", "05-device-explorer-plist.png", delay_ms=800)
            report["scenarios"]["explorer"] = {
                "status": "PASS",
                "editorClasses": plist.get("editorClasses"),
                "appCount": exp.get("appCount"),
            }
            print("[kift-e2e] [S5] PASS")

        # S6: Native XCTest Runner via SMTRunner
        if want("test") and is_sample:
            print("[kift-e2e] [S6] Running XcodeTestRunConfiguration (SmokeTests) via SMTRunner...")
            test_res = client.call("/test/run", {"testPlan": "SmokeTests", "timeoutSec": 180}, timeout=210)
            assert_true(test_res.get("exitCode") == 0, f"XCTest run failed: {test_res}")
            assert_true(test_res.get("passedCount", 0) >= 4, f"Expected >=4 passed tests in SMTRunner: {test_res}")
            assert_true(test_res.get("failedCount", 0) == 0, f"Unexpected failed tests: {test_res}")
            client.call("/editor/open", {"path": str(test_swift), "line": 6, "column": 1})
            client.call("/ui/prepareCapture", {
                "width": 1440,
                "height": 900,
                "expandToolWindow": "Run",
                "maxDepth": 4,
                "showPassedTests": True,
                "hideToolWindows": ["Project", "Debug", "Apple Workspace", "Apple Device Explorer"],
            })
            capture("ideFrame", "06-xctest-runner-gutter.png", delay_ms=800)
            report["scenarios"]["test"] = {
                "status": "PASS",
                "passedCount": test_res.get("passedCount"),
                "failedCount": test_res.get("failedCount"),
            }
            print("[kift-e2e] [S6] PASS")

        # S7: Zero uncaught Kift plugin errors gate
        errs = client.call("/errors")
        kift_errors = [
            e for e in errs.get("errors", [])
            if "com.bennyhuo.kift" in (e.get("throwable") or "") or "com.bennyhuo.kift" in (e.get("message") or "")
        ]
        report["errors"] = kift_errors
        assert_true(len(kift_errors) == 0, f"Uncaught Kift plugin exceptions detected:\n{json.dumps(kift_errors, indent=2)}")
        report["scenarios"]["errorGate"] = {"status": "PASS", "kiftErrorCount": 0, "totalIdeErrors": errs.get("count", 0)}
        print(f"[kift-e2e] [S7] PASS (0 Kift errors)")

        return report
    finally:
        if client is not None and not keep_open:
            try:
                client.call("/ide/shutdown", {}, timeout=10)
            except Exception:
                pass
            try:
                ide_proc.wait(timeout=20)
            except subprocess.TimeoutExpired:
                if ide_jvm_pid:
                    try:
                        os.kill(ide_jvm_pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                try:
                    os.killpg(os.getpgid(ide_proc.pid), signal.SIGTERM)
                except ProcessLookupError:
                    pass
        elif not keep_open:
            if ide_jvm_pid:
                try:
                    os.kill(ide_jvm_pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
            if ide_proc.poll() is None:
                try:
                    os.killpg(os.getpgid(ide_proc.pid), signal.SIGTERM)
                except ProcessLookupError:
                    pass
        log_fp.close()
        (ARTIFACTS_DIR / "e2e-report.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="Kift AI-Automated End-to-End Verification Runner")
    parser.add_argument("mode", choices=["unit", "native", "ide", "all"], help="Verification tier to execute")
    parser.add_argument("--project", default=str(REPO_ROOT / "sample"), help="Target KMP project path for IDE E2E")
    parser.add_argument(
        "--scenarios",
        default="all",
        help="Comma-separated IDE scenarios: all or subset of workspace,bridge,gutter,debug,explorer,test",
    )
    parser.add_argument("--keep-open", action="store_true", help="Keep sandbox IDE open after IDE E2E finishes")
    parser.add_argument("--startup-timeout", type=int, default=180, help="Sandbox IDE startup timeout in seconds")
    args = parser.parse_args()

    try:
        if args.mode in ("unit", "all"):
            run_gradle(["test", "verifyPlugin"])
        if args.mode in ("native", "all"):
            run_gradle(["testNativeE2E"])
        if args.mode in ("ide", "all"):
            scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip()]
            report = run_ide_e2e(
                project_path=Path(args.project).resolve(),
                scenarios=scenarios,
                keep_open=args.keep_open,
                startup_timeout=args.startup_timeout,
            )
            print("\n=== Kift Tier 2 IDE E2E Summary ===")
            print(json.dumps(report, indent=2))
        return 0
    except Exception as exc:
        print(f"\n[kift-e2e] FAILED: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
