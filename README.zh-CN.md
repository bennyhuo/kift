<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="src/main/resources/META-INF/pluginIcon_dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="src/main/resources/META-INF/pluginIcon.svg">
    <img src="src/main/resources/META-INF/pluginIcon.svg" width="96" height="96" alt="Kift Logo">
  </picture>

  <h1>Kift</h1>

  <p>
    <strong>面向 Android Studio &amp; IntelliJ IDEA 的 Kotlin® Multiplatform iOS &amp; Apple 原生开发插件</strong>
  </p>

  <p>
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT"></a>
    <img src="https://img.shields.io/badge/IDE-2026.2%E2%80%932026.3-orange.svg" alt="IDE 2026.2-2026.3">
    <img src="https://img.shields.io/badge/Platform-macOS-lightgrey.svg" alt="macOS">
  </p>

  <p>
    <a href="README.md">English</a> · <strong>中文</strong>
  </p>
</div>

<br/>

基于 Xcode 原生 `sourcekit-lsp` 与 `lldb-dap`，提供任意路径多 Xcode / SwiftPM 工程挂载、Swift / ObjC ↔ Kotlin 双向符号跳转、零 JIT 延迟 LLDB 调试与内存布局检查器、Apple Device Explorer 与二进制 `.plist` 解码、Xcode 15+ 风格统一 iOS Console，以及原生 XCTest / Test Plan 运行配置。

## 功能效果预览

<table>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/01-apple-workspace-editor.png">
        <img src="docs/images/01-apple-workspace-editor.png" alt="Apple Workspace 与 Swift 编辑器"/>
      </a>
      <br/>
      <b>1. 多工作区挂载与 <code>sourcekit-lsp</code> 智能</b><br/>
      同时挂载 <code>.xcworkspace</code>、<code>.xcodeproj</code> 与独立 SwiftPM 包，复用 Xcode 共享 DerivedData 索引。
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/03-swift-breakpoint-debug.png">
        <img src="docs/images/03-swift-breakpoint-debug.png" alt="Swift 断点调试"/>
      </a>
      <br/>
      <b>2. 原生 Swift 断点调试</b><br/>
      基于 <code>lldb-dap</code> 命中 Swift 断点，清晰展示 Swift 调用栈、局部变量与桥接 Kotlin 对象。
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/04-kotlin-breakpoint-debug.png">
        <img src="docs/images/04-kotlin-breakpoint-debug.png" alt="Kotlin/Native 断点调试"/>
      </a>
      <br/>
      <b>3. 跨语言断点与零 JIT 变量格式化</b><br/>
      同一会话内无缝从 Swift 穿透至 Kotlin/Native 断点，内置零 JIT 格式化器瞬间展开复杂对象与集合。
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/02-memory-layout-inspector.png">
        <img src="docs/images/02-memory-layout-inspector.png" alt="Kotlin/Native 对象内存布局检查器"/>
      </a>
      <br/>
      <b>4. Kotlin/Native 对象内存布局检查器</b><br/>
      可视化字节偏移条、对齐 Padding 空洞、GC 引用槽、容器底层开销及实时 Objective-C <code>associatedObject_</code>。
    </td>
  </tr>
  <tr>
    <td width="50%" valign="top">
      <a href="docs/images/05-device-explorer-plist.png">
        <img src="docs/images/05-device-explorer-plist.png" alt="Apple Device Explorer 与二进制 Plist 预览"/>
      </a>
      <br/>
      <b>5. Apple Device Explorer 与二进制 <code>.plist</code> 解码</b><br/>
      侧边栏直览模拟器/真机 App 沙盒目录，点击二进制 <code>.plist</code> 自动解码为高亮 XML 视图。
    </td>
    <td width="50%" valign="top">
      <a href="docs/images/06-xctest-runner-gutter.png">
        <img src="docs/images/06-xctest-runner-gutter.png" alt="XCTest 运行器与 Gutter 图标"/>
      </a>
      <br/>
      <b>6. 原生 XCTest 运行器与编辑器 Gutter</b><br/>
      支持 XCTest / Swift Testing、Xcode Test Plan 与行号旁一键单测运行，无缝接入原生测试树。
    </td>
  </tr>
</table>

> 点击任意缩略图即可查看 2× HiDPI 原图。

## 功能对比：Kift vs 官方 Kotlin Multiplatform 插件

| 能力 | 官方 KMP 插件 | Kift | 核心差异说明 |
| :--- | :---: | :---: | :--- |
| **Swift / ObjC / `.swiftinterface` IDE 智能** | `◐`（≤ 2026.2.1）<br>`❌`（≥ 2026.2.2 / 2026.3） | `✅` | 官方已在新版正式移除 Swift 支持；Kift 基于系统 `sourcekit-lsp`，持续支持最新 Xcode / Swift / ObjC |
| **Xcode / SwiftPM 工程挂载** | `◐` | `✅` | 官方仅自动识别 KMP 目录内的单个工程且无法自选；Kift 支持任意外部路径、同时挂载多个并按需激活/停用（含 CocoaPods 源码依赖） |
| **索引机制与资源占用** | `◐`（≤ 2026.2.1）<br>`❌`（≥ 2026.2.2 / 2026.3） | `✅` | 官方旧版维护独立索引缓存，大工程易卡死或占满磁盘；Kift 直接复用 Xcode 共享 DerivedData 索引，零重复缓存，支持一键触发共享索引构建 |
| **Kotlin ↔ Swift / ObjC 双向跳转** | `◐`（≤ 2026.2.1）<br>`❌`（≥ 2026.2.2 / 2026.3） | `✅` | 额外支持 Kotlin cinterop 跳过 `.klib` 直达 ObjC `.h` / Swift `@objc` 源码，且支持在 ObjC `.h` 头文件上基于符号解析反向跳回 Kotlin |
| **跨语言 Call Hierarchy** | `❌` | `✅` | 支持在 Kotlin 函数上直接查看 Swift / ObjC 调用方层级 |
| **iOS App 构建、运行与断点调试** | `✅` | `✅` | 直接基于 Xcode 官方 `lldb-dap`，无私有 API 依赖，提供结构化 Build 诊断与独立 LLDB 控制台 |
| **Kotlin/Native 调试变量格式化** | `◐` | `✅` | 内置零 JIT 缓存格式化器，复杂对象几乎瞬间展开，格式对齐 Swift 并可开关内存地址 |
| **Kotlin/Native 对象内存布局检查器** | `❌` | `✅` | 可视化字节偏移条形图、对齐 Padding 空洞、GC 引用槽、容器底层数组开销、实时识别并展示 Objective-C `associatedObject_`（类名/描述/ivars）及双击下钻 |
| **Apple Device Explorer（iOS 沙盒浏览器 + 二进制 `.plist` 解码）** | `❌` | `✅` | 类 Android Device Explorer 侧边栏体验，浏览模拟器与真机 App 沙盒目录、上传/下载/删除、Finder 打开、自动解码二进制 `.plist` 及模拟器截图/Deep Link/深浅色切换 |
| **Xcode 15+ 风格统一 iOS Console** | `❌` | `✅` | Run/Debug 共用，元数据实时开关原地重绘、`-排除` 过滤、模拟器 `os.Logger` 结构化流与 `NSLog` 去重、`file:line` 点击跳源码 |
| **原生 XCTest 运行配置 & 编辑器单测 Gutter** | `✅` | `✅` | 复用 `xcodebuild test` 与标准 IDE 测试树，支持 XCTest / Swift Testing、Xcode Test Plan、编辑器行号旁一键运行单个用例与失败源码定位 |
| **Compose `commonMain` 预览 / Desktop Hot Reload / Compose Resources** | `✅` | `❌` | 属于 Compose UI 工具链能力，与 Kift 的 iOS / Native 工程定位互补 |

## 构建与测试

```bash
./gradlew test                   # 运行 JUnit 4 单元测试与 sourcekit-lsp 集成测试
./gradlew buildPlugin            # 生成 build/distributions/kift-<version>.zip
./gradlew verifyPlugin           # 使用 IntelliJ Plugin Verifier 校验本地 IDE 兼容性
./gradlew runIde                 # 启动挂载本插件的沙箱 IDE 实例
./gradlew testNativeE2E          # Tier 1：基于 sample/ 的真实 Xcode / Simulator / lldb-dap / sourcekit-lsp 端到端测试
python3 scripts/kift_e2e.py all  # 全量三层自动化验收（单测 + 原生工具链 E2E + 真实 Android Studio 沙箱 E2E & HiDPI 截图）
```

- **全功能示例工程**：可直接用 Android Studio 打开 [`sample/`](sample/) 体验全部特性（详见 [`sample/README.md`](sample/README.md)）。
- **自动化端到端验证指南**：详见 [`docs/E2E_VERIFICATION.md`](docs/E2E_VERIFICATION.md)。

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。

> 免责声明：Kift 是独立第三方插件，与 JetBrains、Kotlin Foundation 或 Apple Inc. 无隶属或官方背书关系。Kotlin® 为 Kotlin Foundation 注册商标；Xcode®、Swift® 与 iOS® 为 Apple Inc. 商标。
