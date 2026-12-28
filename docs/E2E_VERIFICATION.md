# Kift AI 自动化端到端验证指南

本仓库内置一套完整的三层自动化验证体系，配合位于 [`sample/`](../sample/) 的全功能 KMP + iOS Showcase 示例工程，既可供开发者手动打开体验与截取插件发布宣传图，也可供 AI 代理零人工介入、零抢占屏幕焦点地完成全链路端到端回归验证。

## 三层验证架构

| 层级 | 命令 | 验证范围 | 耗时（热缓存） |
| :--- | :--- | :--- | :---: |
| **Tier 0：单元测试与兼容性门禁** | `python3 scripts/kift_e2e.py unit` | `./gradlew test verifyPlugin`（解析器、索引、格式化器单测 + IntelliJ Plugin Verifier） | ~15s |
| **Tier 1：原生 Apple 工具链真实 E2E** | `python3 scripts/kift_e2e.py native` | `./gradlew testNativeE2E`：真实编译 `KiftShared.framework` 与 cinterop、`xcodebuild`、真实 `sourcekit-lsp`、真实 iOS Simulator + `lldb-dap`（含 Kotlin/Native 64B 内存布局、2B padding、ObjC `associatedObject_` 与 `ArrayList` 底层容量）、真实 `AppleUnifiedLogStreamer` OSLog/NSLog 去重、沙盒文件 CRUD + 二进制 `.plist` 解码、真实 `xcodebuild test`（Test Plan & `-only-testing`） | ~35s |
| **Tier 2：真实 Android Studio 沙箱 E2E** | `python3 scripts/kift_e2e.py ide` | 启动挂载 Kift 与测试专用伴生插件 [`ide-driver/`](../ide-driver/) 的独立沙箱 Android Studio（`build/e2e-sandbox/`），通过本机随机端口 + Token 鉴权的 HTTP JSON-RPC 驱动 IDE 执行 S1–S7 全套场景，离线离屏渲染 2x HiDPI PNG 截图并做零未捕获异常门禁 | ~40s |
| **全量流水线** | `python3 scripts/kift_e2e.py all` | 依次执行 `unit` → `native` → `ide`，输出结构化报告 `build/e2e-artifacts/e2e-report.json` | ~90s |

> **零生产污染保证**：[`ide-driver/`](../ide-driver/) 是独立的测试子模块，仅在 `runIdeE2E` 沙箱任务中加载，`./gradlew buildPlugin` 生成的发布包 `build/distributions/kift-<version>.zip` 绝对不包含任何 `ide-driver` 代码或配置。

---

## Tier 2 沙箱 IDE 场景清单（S1–S7）

| 编号 | 场景名 (`--scenarios`) | 验证内容 | 自动产出截图 |
| :--- | :--- | :--- | :--- |
| **S1** | `workspace` | 导入多 Apple 工作区（`KiftShowcase.xcworkspace` + 独立 SwiftPM `KiftDesignKit/Package.swift`），验证 Run/Test 运行配置自动同步 | `01-apple-workspace-editor.png` |
| **S2** | `bridge` | 真实 `sourcekit-lsp` 运行态验证、Swift → Kotlin、ObjC → Kotlin、Kotlin cinterop → ObjC `.h`、ObjC `.h` → Kotlin 反向导航、Exported ObjC/Swift API 预览、跨语言 Call Hierarchy | — |
| **S3** | `gutter` | Swift XCTest、Swift Testing (`@Test` / `@Suite`) 与 ObjC XCTest 的编辑器 Gutter 行号运行标记 | — |
| **S4** | `debug` | 真实 `lldb-dap` 同会话跨语言调试：先命中 `ShowcaseViewModel.swift` 断点（`AppleLineBreakpointType`）校验 Swift + 桥接 Kotlin 变量，再 Resume 命中 `ShowcaseEngine.kt` 断点并打开真实 `KotlinMemoryLayoutDialog`（校验 2B padding 与 `KiftSharedDiagnosticSnapshot` ObjC `associatedObject_`） | `02-memory-layout-inspector.png`<br>`03-swift-breakpoint-debug.png`<br>`04-kotlin-breakpoint-debug.png` |
| **S5** | `explorer` | `Apple Device Explorer` 枚举已启动模拟器与 `com.bennyhuo.kift.showcase` 沙盒、打开并校验 `BinaryPlistFileEditorProvider` 自动 XML 解码 `Documents/showcase-config.plist` | `05-device-explorer-plist.png` |
| **S6** | `test` | 通过 `XcodeTestRunConfiguration`（`SmokeTests` Test Plan）运行真实 XCTest 并校验 `SMTRunner` 测试树通过数（>= 4，0 失败） | `06-xctest-runner-gutter.png` |
| **S7** | 自动附加 | 读取 IDE `MessagePool`，断言 `com.bennyhuo.kift` 命名空间零未捕获异常 | `build/e2e-artifacts/e2e-report.json` |

---

## 常用执行方式

```bash
# 1. 全量三层验证（推荐改动收尾前运行）
python3 scripts/kift_e2e.py all

# 2. 仅运行特定 IDE 场景（例如快速回归调试与内存布局）
python3 scripts/kift_e2e.py ide --scenarios workspace,debug

# 3. 跑完 IDE E2E 后保持沙箱 Android Studio 打开，方便人工体验或手动调整截图
python3 scripts/kift_e2e.py ide --keep-open

# 4. 针对外部业务 KMP 仓库做一键冒烟验证
python3 scripts/kift_e2e.py ide --project /path/to/external-kmp-repo
```

## 产物目录

运行结束后，所有结构化日志、快照与发布级 2x HiDPI 截图位于 `build/e2e-artifacts/`（已被 `.gitignore` 忽略）：

- `build/e2e-artifacts/e2e-report.json`：机器可读的 Tier 2 验收报告与截图元数据
- `build/e2e-artifacts/memory-layout-snapshot.txt`：Tier 1 真实 LLDB `kift-layout` 文本报告快照
- `build/e2e-artifacts/simulator-kift-showcase.png`：iOS Simulator 实机 App 运行截图
- `build/e2e-artifacts/screenshots/*.png`：Android Studio 2x HiDPI 离屏截图（不抢焦点、无需 macOS 录屏权限）

## 手动体验与插件发布截图

如需手动打开示例工程体验或微调发布图，请直接用 Android Studio 打开 [`sample/`](../sample/)，完整操作清单见 [`sample/README.md`](../sample/README.md)。
