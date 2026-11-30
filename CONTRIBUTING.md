# 贡献指南

感谢你帮助改进 EasyTier Compose。本文面向开发者，集中说明开发环境、构建流程、技术架构和贡献约定。
安装与日常使用请参阅 [README](README.md)。

## 开始之前

> **问题反馈首选酷安**：GitHub 通知可能遗漏，建议在[酷安帖子](https://www.coolapk.com/feed/73073722)的评论区提交问题。
> 也可在 [Twitter @Cat09MeowO](https://twitter.com/Cat09MeowO) 最新 EasyTierCompose 帖子的评论区反馈；受 Twitter 反垃圾机制影响，评论可能不可见，因此更推荐酷安。

- 在 [Issues](https://github.com/originalFactor/EasyTierCompose/issues) 中检查是否已有相关问题或建议；较大的功能或行为变更建议先讨论。
- Bug 报告应包含应用版本、Android 版本、设备架构、连接模式、复现步骤、预期结果及必要日志。
- 提交配置和日志前，移除网络密钥、私钥、配置服务器令牌、签名凭据及其他敏感信息。
- 保持变更聚焦，避免将无关重构、格式化和功能修改放在同一个 Pull Request 中。

## 开发环境

构建版本以仓库中的配置文件为准，尤其是 [版本目录](gradle/libs.versions.toml)、[应用构建脚本](app/build.gradle.kts) 和 [Gradle Wrapper](gradle/wrapper/gradle-wrapper.properties)。

| 项目 | 当前配置 |
| --- | --- |
| Gradle | 9.9.2，使用仓库自带 Wrapper |
| Android Gradle Plugin | 9.5.3 |
| JDK | Gradle Daemon 使用 21；Java source/target compatibility 为 11 |
| Android SDK | minSdk 24 / targetSdk 36 / compileSdk 37 |
| Android SDK Build Tools | 37.0.0 |
| Android NDK | 30.0.16248370 |
| CMake | 4.1.2，用于构建 Root TUN JNI |
| APK 架构 | arm64-v8a / x86_64，按 ABI 分包，不生成通用 APK |

安装可启动 Gradle 的 JDK，并通过 Android SDK Manager 准备所需 SDK、NDK 和 CMake，接受相关许可证。
Daemon 的 JDK 版本由 [gradle-daemon-jvm.properties](gradle/gradle-daemon-jvm.properties) 固定；首次构建时，Gradle 可通过 foojay-resolver 下载对应 JDK。

普通 Android 构建使用仓库内的预构建 EasyTier 核心库，不需要安装 Rust，也不需要重新编译核心。

## 获取源码与构建

### 获取源码

```sh
git clone https://github.com/originalFactor/EasyTierCompose.git
cd EasyTierCompose
```

EasyTier-Core 是上游源码子模块，不参与 Gradle 构建。需要查看、修改或重新构建核心时，再初始化子模块：

```sh
git submodule update --init --recursive
```

### 构建与安装

以下命令在仓库根目录执行：

```sh
# 构建 Debug APK
./gradlew :app:assembleDebug

# 构建并安装到已连接的设备
./gradlew :app:installDebug

# 构建 Release APK
./gradlew :app:assembleRelease
```

Windows PowerShell 中将 `gradlew` 替换为 `gradlew.bat`，并使用 `.\gradlew.bat` 调用。
Debug APK 输出到 `app/build/outputs/apk/debug/`，Release APK 输出到 `app/build/outputs/apk/release/`。

Release 构建会启用 R8 full mode、代码混淆及资源裁剪；发布前需准备签名配置，并保留对应混淆映射文件。
签名变量和本地配置格式见 [keystore.properties.example](keystore.properties.example)，发布与性能验证说明见 [docs/RELEASE.md](docs/RELEASE.md)。

## 架构与技术栈

应用为单 Activity、单 `:app` 模块，包名为 `cc.ptoe.easytier.compose`。

| 位置 | 职责 |
| --- | --- |
| [MainActivity.kt](app/src/main/java/cc/ptoe/easytier/compose/MainActivity.kt) | 应用入口、依赖注入及系统授权流程 |
| [core/](app/src/main/java/cc/ptoe/easytier/compose/core/) | JNI 门面、运行时编排、配置生成与校验、TOML 导入及网络信息解析 |
| [data/](app/src/main/java/cc/ptoe/easytier/compose/data/) | 配置与运行时模型、DataStore 持久化 |
| [transport/](app/src/main/java/cc/ptoe/easytier/compose/transport/) | 运行时传输接口、VPN Service 与 Root TUN 实现 |
| [ui/](app/src/main/java/cc/ptoe/easytier/compose/ui/) | Compose 根界面、ViewModel、屏幕、共享组件和主题 |
| [aidl/](app/src/main/aidl/cc/ptoe/easytier/compose/transport/root/) | Root 服务 IPC 接口及 Parcelable 声明 |
| [cpp/](app/src/main/cpp/) | Root TUN 的 C++ / JNI 实现 |

- **界面**：Kotlin 2.2.10、Jetpack Compose BOM 2026.02.01、Material 3、Material Icons Extended。屏幕宽度达到 840 dp 时使用 NavigationRail，否则使用 NavigationBar。
- **AndroidX**：Activity Compose 1.13.0、Lifecycle 2.11.0、DataStore 1.2.1、Core KTX 1.19.0。
- **异步与序列化**：Coroutines 1.10.2、Serialization 1.9.0；运行时使用 IO 协程域、SupervisorJob 和 Mutex 串行化启停。
- **Root 与原生层**：[libsu](https://github.com/topjohnwu/libsu) 6.0.0 提供 RootService IPC；Root TUN JNI 使用 C++20。
- **配置处理**：表单生成结构化 TOML，由原生 `parseConfig` 校验；[tomlj](https://github.com/tomlj/tomlj) 1.1.1 用于 TOML 导入。

编辑器覆盖基础网络、peers、路由、IPv6、端口转发、VPN Portal、Secure Mode、STUN、白名单及通用 / P2P / KCP / QUIC flags。
持久化包含多配置、选中状态及损坏数据备份恢复；全局设置与各配置分开存储。

## 运行模式

| 维度 | VPN Service | Root TUN |
| --- | --- | --- |
| 实现 | `VpnService.Builder` | Root 进程中的 `/dev/net/tun` 与 netlink |
| 授权 | 系统 VPN 授权 | libsu RootService IPC，需要 root |
| 核心运行位置 | 应用进程 | Root daemon 进程 |
| 前台服务 | `specialUse` 类型的 VPN 前台服务 | 不使用应用侧 VPN 前台服务 |
| Magic DNS | 支持 `100.100.100.101` | 支持，额外保存、切换并恢复系统 DNS |
| 网卡 | Android VPN 虚拟接口 | 本地配置默认使用 `easytier0` |

No TUN 是跳过虚拟网卡创建的选项，不能因此隐藏或忽略运行模式选择。
Root 模式即使启用了 No TUN，也仍在 root daemon 中运行，并保留 `socket_mark = 0x20000` 和 `bind_device = false`，确保核心流量绕过其他 VPN 的 TUN。

配置服务器模式由服务器持有网络配置，不能套用本地 TOML 的覆盖逻辑；其接口、路由及 DNS 生命周期另见 [配置服务器说明](docs/CONFIG_SERVER.md)。

## 原生库

两个原生库的来源和更新方式不同：

| 原生库 | 来源 | 构建方式 |
| --- | --- | --- |
| `libroot_tun_jni.so` | [root_tun_jni.cpp](app/src/main/cpp/root_tun_jni.cpp) | Gradle externalNativeBuild 调用 CMake 自动构建 |
| `libeasytier_android_jni.so` | [上游 Android JNI](EasyTier-Core/easytier-contrib/easytier-android-jni/) | 使用预构建产物，按 ABI 存放在 `app/src/main/jniLibs/` |

**不要将 EasyTier Rust 核心纳入 Gradle 构建。**

只有更新核心时，才需要准备 Rust、Android NDK 和 cargo-ndk，并在初始化子模块后运行上游脚本：

```sh
cd EasyTier-Core/easytier-contrib/easytier-android-jni
./build.sh
```

脚本当前默认只构建 `arm64-v8a`。需要同时更新 `x86_64` 时，应先调整脚本中的目标架构配置，确保应用支持的两个 ABI 都有对应产物。
将该 JNI 目录下 `target/android/` 中生成的库按 ABI 拷贝到应用的 `app/src/main/jniLibs/`；不要直接照搬上游示例中的 Java JNI 类或调用方式。

原生符号由 `com.easytier.jni.EasyTierJNI` 持有，应用代码统一经 `core.EasyTierJni` 调用。
更新库或 AIDL / Parcelable 后应重新构建，并在对应架构的设备上验证加载、启停和授权流程。

## 权限

[AndroidManifest.xml](app/src/main/AndroidManifest.xml) 中与网络运行相关的权限包括：

- `INTERNET`：网络通信。
- `FOREGROUND_SERVICE` 和 `FOREGROUND_SERVICE_SPECIAL_USE`：VPN 前台服务。
- `POST_NOTIFICATIONS`：VPN 状态通知。
- 服务级 `BIND_VPN_SERVICE`：仅系统可绑定 VPN 服务。

VPN 前台服务的 `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` 为 `EasyTier virtual network transport`。

## 开发约定

- **JNI 边界**：应用层只调用 `cc.ptoe.easytier.compose.core.EasyTierJni`，不直接调用 `com.easytier.jni.EasyTierJNI`；保留 JNI 名称和 Root 服务入口所需的 keep rules。
- **连接与生命周期**：不要在 Activity 恢复等普通生命周期回调中新增自动连接；连接应走明确的授权与启动流程，处理授权取消和拒绝。
- **运行中保护**：配置处于 `STARTING` / `RUNNING` 时，不可保存修改、删除或切换 TUN 模式；Reset 应先停止运行时再清空数据。
- **全局设置**：TUN 设备名、`no_tun`、SOCKS5 等选项独立持久化并由所有本地配置共享；调用 `ProfileValidator.validate` 和 `TomlConfigBuilder.build` 时显式传入 `GlobalSettings`。
- **Hostname**：配置留空时从 Android 设备名补全，保持与核心的 hostname 行为一致。
- **TOML 作用域**：根级标量（如 `socks5_proxy`、`credential_file`）必须写在首个数组表头之前，避免误入其他表的作用域。
- **路由**：TUN 远端网络路由必须使用 `RT_SCOPE_UNIVERSE`，不能用 `RT_SCOPE_LINK`，否则可能返回 `EINVAL`。
- **IPv4 解析**：核心返回的 `addr` 是 `u32::from_be_bytes` 形式的大端整数，按大端拆解为点分十进制地址。
- **清理与恢复**：停止、启动失败和配置更新时，保持接口、路由、DNS 与后台会话的清理及恢复逻辑一致。

更多仓库约束见 [AGENTS.md](AGENTS.md)；核心配置字段差异见 [CORE_MAIN_CONFIG_DIFF.md](docs/CORE_MAIN_CONFIG_DIFF.md)。

## 测试与验证

运行 Android 单元测试：

```sh
./gradlew :app:testDebugUnitTest
```

主要覆盖范围：

- `ProfileConfigTest`：结构化 TOML、port forward / VPN portal / secure mode / flags、`rootTunSpec`、全局设置覆盖，以及 CIDR / MTU / peers / SOCKS5 端口 / bps 限制等校验。
- `TomlProfileImporterTest`：TOML 导入。
- `NetworkInfoTest`：核心返回的网络信息解析。
- `ConfigServerTest`：配置服务器 URL、持久化、网络设置和生命周期快照等行为。

测试源文件位于 [app/src/test/](app/src/test/)。配置校验测试通过注入 `NativeConfigParser` 桩绕过真实 JNI。
修改配置生成、校验、解析或模型后，请运行上述测试；修改 AIDL、原生接口或打包方式后，还需构建 APK。

单元测试不能替代真机验证。涉及连接流程时，请验证 VPN 授权、Root 授权、连接、断开及资源清理；涉及配置服务器时，还需使用真实服务器验证分配、更新、删除和重连。
涉及界面时，请检查手机和平板布局；涉及发布优化时，请按 [Release 文档](docs/RELEASE.md) 验证两个传输模式。

## 提交变更

1. Fork 仓库，从自己的分支开始修改。
2. 保持既有代码风格；代码注释和提交信息以英文为主。
3. 为行为变更运行相关测试，并在必要时补充能复现问题的测试。
4. 更新受影响的用户文档或开发说明，不提交签名文件、密钥、构建输出或无关文件。
5. 提交 Pull Request，说明变更目的、关联 Issue、验证命令与结果；涉及界面的变更附上截图。

应用代码使用 [GPLv3 或更新版本](LICENSE)，EasyTier 核心遵循其 [LGPLv3 许可证](EasyTier-Core/LICENSE)。修改或重新分发上游代码时请保留相应许可说明。
