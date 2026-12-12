# TGX 媒体筛选（Telegram X LSPosed 模块）

为 Android 版 **Telegram X**（`org.thunderdog.challegram`）群组/频道的 **Media（媒体）** 与 **Videos（视频）** 标签页增加本地筛选功能，支持 Realme GT5 Pro / Android 17 + KernelSU + LSPosed 环境。

## 功能特性

- **媒体类型筛选**：在 `Media / 媒体` 标签页可切换 **全部媒体** / **仅图片** / **仅视频**（通过 TDLib 服务端 `SearchMessagesFilter` 实现，零多余开销）；在独立 `Videos / 视频` 标签页直接提供时长筛选。
- **自定义视频最小时长**：支持快捷预设（不限、15秒、30秒、1分钟、3分钟、5分钟、10分钟）或任意自定义「分 + 秒」（如 `1 分 0 秒` 即只显示 1 分钟以上视频）。
- **多页自动扫描与无缝续载**：遇到连续大量短视频时自动向后翻页扫描（单批最多 30 页 / 3000 条），并维护游标映射保证上滑加载更多不断档；若单批未命中结果且仍有更早历史，可在弹窗点击「继续扫描更早消息」。
- **记忆筛选条件**：支持勾选「记住此筛选条件」，偏好保存在 Telegram X 应用内部 `SharedPreferences`，不依赖 `XSharedPreferences`，兼容 Android 17 SELinux 限制。
- **抗 R8 混淆设计**：仅锚定 Telegram X `proguard-rules.pro` 明确保留的 `org.drinkless.tdlib.Client`、`TdApi$*` 及 `MediaRecyclerView`，其余控制器与列表字段全部运行时反射发现。

## 构建 APK

当前工程不依赖 AndroidX，可用以下任意一种方式打包：

### 方式一：GitHub Actions 云端一键打包（推荐，无需本机配环境）

1. 将 `TGXMediaFilter` 目录上传到你自己的 GitHub 仓库（确保包含 `.github/workflows/build.yml`）。
2. 在 GitHub 仓库页面点击 **Actions** -> 选择 **Build APK** -> 点击 **Run workflow**（或推送代码自动触发）。
3. 构建完成后在页面底部的 **Artifacts** 下载 `TGXMediaFilter-debug-apk`，解压得到 `app-debug.apk`。

### 方式二：本机 Android Studio / Gradle 构建

1. 确保本机已安装 **JDK 17** 与 **Android SDK（Platform 35 / Build-Tools 35）**。
2. 用 Android Studio 打开 `TGXMediaFilter` 目录直接 Build APK，或在项目根目录执行：
   ```bash
   gradle assembleDebug
   ```
   产物路径：`app/build/outputs/apk/debug/app-debug.apk`。

## 安装与激活（Realme GT5 Pro · Android 17 · KernelSU v3.3.2 · LSPosed v2.2.2）

1. 在手机上安装编译好的 `app-debug.apk`。
2. 打开 **KernelSU 管理器（v3.3.2）**，确认 **Zygisk（如 ReZygisk / Zygisk Next）** 与 **LSPosed（v2.2.2 build 7954）** 已正常加载，且未对 `Telegram X` 启用会阻断 Zygisk 注入的「卸载模块 / 隐藏」规则。
3. 打开 **LSPosed 管理器** -> **模块** -> 启用 **TGX 媒体筛选** -> 在作用域中勾选 **Telegram X (`org.thunderdog.challegram`)**。
4. 强行停止 **Telegram X** 后重新打开。
5. 进入任意群组或频道简介页的 **Media / 媒体** 或 **Videos / 视频** 标签页，右下角会出现「筛选」悬浮胶囊按钮，点击即可配置条件。

## 排查建议

- **看不到悬浮「筛选」按钮**：
  1. 在 LSPosed 管理器 -> **日志** 中搜索 `[TGXMediaFilter]`，确认是否出现 `Loaded in org.thunderdog.challegram` 与 `Hooked ... Client.send`、`Hooked MediaRecyclerView constructors`。
  2. 若完全无日志，多为 KernelSU 对 Telegram X 启用了模块卸载（Unmount modules）或 Zygisk 未对该应用注入，请在 KernelSU 应用列表中放行 Telegram X 的模块注入后强行重启应用。
- **筛选超过 1 分钟的视频时加载较慢**：
  Telegram 服务端不支持按视频时长搜索，模块只能按页拉取后本地过滤 `Video.duration`，群内连续短视频越多，翻页扫描次数越多；若 30 页后仍显示 0 条，可点击胶囊并在弹窗中选择「继续扫描更早消息」。
