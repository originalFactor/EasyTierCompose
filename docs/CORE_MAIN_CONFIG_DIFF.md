# EasyTier-Core 与 main 的配置变更审查

## 比较范围

本报告记录 EasyTier-Core 从当前子模块提交升级到本地 `main` 时，与配置文件、配置格式、解析和持久化相关的变化。

| 项目 | 审查时的值 |
|---|---|
| 子模块 | `EasyTier-Core/` |
| 当前 HEAD | `81487c36`，detached HEAD |
| 本地 main | `ea2d6be5` |
| 提交关系 | 当前 HEAD 是 main 的祖先 |
| 正向比较 | `git diff HEAD main` |
| 全部差异规模 | 746 个文件，145337 行新增、26822 行删除 |

以上引用是审查时的快照，不表示远端 main 的最新状态。本报告不是全部 diff 的逐行转储，而是配置相关变更的分类清单。

由于 HEAD 是 main 的祖先，`git diff main...HEAD` 为空，不能用来查看 main 相对当前子模块新增的变化。复查本报告对应的固定范围可使用：

```bash
git -C EasyTier-Core diff 81487c36 ea2d6be5
git -C EasyTier-Core diff --name-status 81487c36 ea2d6be5
```

下文除 Android 应用路径外，文件路径均相对于 `EasyTier-Core/`。

## 一、运行时配置格式与语义

### 1. Flags 及字段存在性

相关文件：

- `easytier-proto/proto/common.proto`
- `easytier-proto/proto/annotations.proto`，新增
- `easytier-core/src/config/toml.rs`
- `easytier-core/src/config/api_input.rs`

`FlagsInConfig` 被新的 `Flags` 体系替代，TOML 配置使用 `FlagsPatch` 保存字段存在性。配置处理区分未设置、显式 false 和显式默认值；序列化可以省略未设置的默认项，同时保留显式提供的值。

新增 flag：

| 字段 | 用途 |
|---|---|
| `prefer_peer_relay` | Peer relay 偏好 |
| `enable_udp_fec` | UDP FEC |
| `enable_udp_fec_kcp` | KCP 对应的 UDP FEC 开关 |
| `enable_udp_fec_quic` | QUIC 对应的 UDP FEC 开关 |

新增 protobuf 元数据描述字段默认值、API 拼写、否定语义、表单属性及废弃状态。需要区分 TOML 键和 API 别名，不能把两者当作相同配置格式直接替换：

| TOML 字段 | API 别名 | 关系 |
|---|---|---|
| `enable_encryption` | `disable_encryption` | 取反 |
| `enable_ipv6` | `disable_ipv6` | 取反 |
| `accept_dns` | `enable_magic_dns` | 别名 |
| `private_mode` | `enable_private_mode` | 别名 |

`CompressionAlgoPb` 同时新增 `Lzo` 枚举值。

### 2. NetworkConfig 与管理 API

相关文件：

- `easytier-proto/proto/api_manage.proto`
- `easytier-proto/proto/api_config.proto`
- `easytier-core/src/config/api.rs`
- `easytier-core/src/config/api_input.rs`

`NetworkConfig` 新增或扩展字段：

- `prefer_peer_relay`
- `dhcp_ipv4_cidr`
- `dhcpv6`
- `dhcp_ipv6_cidr`
- `dns`
- `enable_udp_fec`
- `enable_udp_fec_kcp`
- `enable_udp_fec_quic`

其他变化：

- `tld_dns_zone` 标记为 deprecated，仍保留兼容支持。
- `VpnPortalConfig` 新增可选 `enabled`；省略时保持启用语义。
- `MyNodeInfo` 新增虚拟 IPv6 信息；这是状态输出变化，不是 TOML 输入字段。
- `InstanceConfigPatch` 新增 `prefer_peer_relay`、`enable_manual_routes` 和 `dns`。

### 3. DHCP 支持 CIDR 和 IPv6

相关文件：

- `easytier-core/src/config/dhcp.rs`，新增
- `easytier-core/src/config/toml.rs`
- `easytier-core/src/config/runtime.rs`
- `easytier-core/src/instance/config.rs`

原有布尔形式仍兼容：

```toml
dhcp = true
```

新增 CIDR 形式，以及 IPv6 DHCP：

```toml
dhcp = "10.0.0.0/24"
dhcpv6 = "fd12::/64"
```

校验约束：

- IPv4 CIDR 前缀长度不超过 30。
- IPv6 CIDR 属于 `fc00::/7` 或 `2000::/3`，前缀长度不超过 126。
- IPv6 配置拒绝 IPv4 CIDR、链路本地地址、组播地址等不支持的范围。

运行时配置新增 DHCP IPv4 CIDR、IPv6 开关及 IPv6 CIDR。由 DHCP 管理的地址族不再按静态地址路径生成对应路由。旧 `get_dhcp()` / `set_dhcp()` 兼容接口仍存在。

### 4. 自定义 DNS 配置

相关文件：

- `easytier-proto/proto/core_config.proto`
- `easytier-proto/src/core_config.rs`
- `easytier-core/src/config/dns.rs`，新增
- `easytier-core/src/config/toml.rs`
- `easytier-core/src/management/full/config_patch.rs`

新增结构：

- `DnsConfigRaw`：domain、zone 列表。
- `DnsZoneConfigRaw`：origin、可选 TTL、记录列表。
- `DnsRecordRaw`：name、记录类型、可选 TTL 和 presentation-format value。
- `DnsRecordType`：支持 A、NS、CNAME、SOA、PTR、HINFO、MX、TXT、AAAA、SRV、NAPTR、CERT、SSHFP、TLSA、CSYNC、SVCB、HTTPS、OPENPGPKEY、CAA、ANAME。

文件配置和管理 API 共用 DNS 编译与校验逻辑，包括：

- zone origin、重复 zone 及 owner 所属范围。
- TTL 一致性、重复 RDATA、单值记录约束。
- CNAME 共存约束、SOA 所在位置。
- 各记录类型的 RDATA 格式，以及 TXT、SVCB、HTTPS 等转义和参数校验。

DNS patch 中未提供的成员保持原值；提供 zone 列表时替换整个列表，显式空列表用于清空。相关管理 patch 保存配置，不等同于立即重新发布全部 DNS 运行时状态。

### 5. VPN Portal 客户端地址要求 CIDR

相关文件：

- `easytier-core/src/config/toml.rs`
- `easytier-core/src/management/full/config_patch.rs`
- `easytier-core/src/instance/config.rs`

`VpnPortalClientConfig.virtual_ip` 从 `Ipv4Addr` 改为 `cidr::Ipv4Inet`。

旧配置：

```toml
virtual_ip = "10.144.144.10"
```

新版要求带前缀，例如：

```toml
virtual_ip = "10.144.144.10/24"
```

主分支测试明确拒绝没有前缀的旧形式。迁移时应使用实际对应的网络前缀，不能统一硬编码为 `/24`。

此外，`enabled = false` 的 VPN Portal 不进入运行时 portal 配置；管理 API 也拒绝对已禁用 portal 执行客户端 patch。

### 6. 手动路由模式与列表分离

相关文件：

- `easytier-proto/proto/api_config.proto`
- `easytier-core/src/config/api_input.rs`
- `easytier-core/src/management/full/config_patch.rs`

`enable_manual_routes` 区分：

1. 自动路由。
2. 手动路由且列表非空。
3. 手动路由且列表显式为空。

显式 true 可以保留空的手动路由列表；false 恢复自动路由；省略时沿用兼容行为。该字段属于管理 API，不能据此假定存在同名 TOML 键。

### 7. 配置持久化与失败回滚

相关文件：

- `easytier-core/src/management/full/config_patch.rs`
- `easytier-web/src/client_manager/managed_config.rs`

文件支持的管理配置更新引入候选配置校验、持久化及提交过程，减少运行时已更新而配置文件未保存的不一致。VPN Portal 热更新在持久化后应用，运行时失败时回滚持久化快照。

相关改动覆盖 DNS、flags、手动路由、VPN Portal 和凭据配置。凭据处理允许不存在持久化实现的场景，不再无条件报错。Web 管理配置还调整了 reconcile、patch、冲突及回滚处理。

这些是配置写入与提交行为变化，不只是配置字段增删。

### 8. STUN 默认值变化

相关文件：

- `easytier-core/src/config/mod.rs`
- `easytier-core/src/instance/config.rs`

新增默认服务器：

| 类型 | 默认值 |
|---|---|
| TCP STUN | `txt:stun-tcp.easytier.cn` |
| TCP IPv6 STUN | `txt:stun-tcp-v6.easytier.cn` |

TCP/UDP IPv6 STUN 的 fallback 和覆盖规则也有调整；未配置与显式空列表不再等价。没有显式覆盖的现有 profile 可能因此获得不同的默认连接行为。

### 9. UDP FEC 的 MTU 校验

相关文件：

- `easytier-core/src/instance/config.rs`

启用 UDP FEC 后会检查 MTU 是否足够容纳额外开销：未加密时 16 字节，启用加密时 44 字节。较小 MTU 与 FEC 的组合可能被拒绝。

### 10. 加密算法与 Secure Mode

相关文件：

- `easytier-core/src/config/encryption.rs`
- `easytier-core/src/config/toml.rs`
- `easytier-core/src/config/mod.rs`

加密算法解析增加大小写不敏感及别名：

- `openssl-aes-gcm`
- `openssl-aes-256-gcm`
- `chacha20-poly1305`
- `openssl-chacha20`

规范名称仍保持原有形式。

Secure Mode 配置规范化会从私钥推导公钥，校验显式公私钥是否匹配，并拒绝不匹配的密钥对；禁用 Secure Mode 时不设置密钥。

### 11. 浏览器表单与 TOML 合并

相关文件：

- `easytier-core/src/config/api_input.rs`
- `easytier-core/src/config/browser.rs`

新增 `FORM_MANAGED_TOML_FIELDS`、`merge_network_config_toml()` 和浏览器 `merge_config` API。

行为包括：

- 替换表单管理的字段。
- 保留未被表单管理的顶层 TOML 字段。
- 规范化 camelCase flag 别名。
- 处理 `instance_name` 的保留和移除。
- 转换新增 DNS、DHCP、FEC、portal enabled 等配置。

主要影响 Web 表单保存路径，不是当前 Compose 应用的直接调用路径。

### 12. TOML 日志配置提示

相关文件：

- `easytier/src/common/config.rs`

加载配置时检测 `[file_logger]` / `[console_logger]`，提示 TOML 中的日志配置被忽略，应使用 CLI flags 或 `ET_*` 环境变量。此处增加的是提示，不应理解为本次才开始忽略这些配置。

### 13. OHRS 配置存储重构

相关文件：

- `easytier-contrib/easytier-ohrs/src/config/repository.rs`
- `easytier-contrib/easytier-ohrs/src/config/schema.rs`
- 同目录 services、storage、types 模块

旧配置和 repository 模块被拆分重组。新实现涉及 UUID 配置 ID 校验、NetworkConfig JSON 规范化、JSON/TOML 转换、运行时快照缓存，以及从 protobuf descriptor 生成 schema。

属于配置存储和 API 实现重构，不等于新增一套 TOML 语法。

## 二、实际配置文件与构建配置

### 1. Magisk 示例运行配置

文件：`easytier-contrib/easytier-magisk/config/config.toml`。

- 注释默认的 `[[peer]]` 示例表头，避免默认启用该示例 peer。
- `[flags]` 中 `foreign_network_whitelist = "*"` 改为 `relay_network_whitelist = "*"`。

这是本次最直接的示例运行配置文件修改。不能仅凭该样例改动判断旧键是否仍被解析器兼容接受。

### 2. 构建、测试、打包与 CI 配置

| 分类 | 文件或路径 | 主要变化 |
|---|---|---|
| Rust target | `.cargo/config.toml` | 增加 powerpc64le musl target 的静态 CRT 配置 |
| 测试执行 | `.config/nextest.toml`，新增 | 超时、JUnit、CI 并发、网络/BPF/性能相关测试的并发隔离 |
| Rust workspace | `Cargo.toml`、各 crate `Cargo.toml` | 成员调整、iOS crate、集中依赖、feature 与版本变更 |
| Rust 依赖锁定 | `Cargo.lock` | 依赖更新 |
| Nix | `flake.lock` | 输入锁定更新 |
| pnpm | `pnpm-workspace.yaml`、`pnpm-lock.yaml` | workspace、hoisting、依赖 override 与锁定更新 |
| JS/TS | `easytier-js/**/package.json`、`tsconfig*.json` | 新 Browser、Cloudflare、Runtime 包及构建配置 |
| 前端 | GUI、Web 的 `package.json` 和相关 TS 配置 | 依赖、测试及脚本调整 |
| Linux 打包 | `easytier-gui/src-tauri/tauri.conf.json` | deb 包增加 `pkexec` / `policykit-1` 依赖，版本升级 |
| Windows 打包 | `easytier-gui/src-tauri/tauri.windows.conf.json` | NSIS installer hook |
| Tauri Android | `easytier-gui/src-tauri/gen/android/` 下 manifest 与 Gradle 配置 | specialUse 前台服务声明、Tile 入口、Kotlin 插件更新 |
| VPN 插件 Android | `tauri-plugin-vpnservice/android/src/main/` | Quick Settings Tile 服务、图标、字符串及 manifest 调整 |
| Tauri 权限 | capabilities、`tauri-plugin-vpnservice/permissions/` | `consume_vpn_tile_action` 及权限 schema |
| CI | `.github/workflows/*.yml`、`Dockerfile` | Go、JS、移动端、OHOS、nightly、release、Docker 和测试流程 |

以上配置不应混入用户 EasyTier TOML 配置迁移清单。Core 仓库中的 Tauri Android manifest 变化也不会自动修改本项目 Compose 应用的 manifest。

## 三、对当前 Android Compose 应用的影响

以下依据当前应用模型、builder 和校验器审查得出；尚未执行与新版 JNI 的端到端兼容性测试。

| 优先级 | 项目 | 当前情况与影响 |
|---|---|---|
| 高 | VPN Portal 客户端 `virtual_ip` | 应用默认值为裸 IPv4，builder 原样输出；main 要求 CIDR。升级 Core 时需要迁移、校验并携带正确前缀 |
| 中 | DHCP CIDR / DHCPv6 | 应用主要使用 DHCP 布尔值与静态地址；旧格式兼容，但没有覆盖新 CIDR 和 IPv6 DHCP 能力 |
| 中 | 新 flags | 未发现 `preferPeerRelay`、UDP FEC 系列对应字段；不能通过现有结构化表单显式配置 |
| 中 | Lzo | 当前压缩枚举为 None/Zstd，未覆盖新 Lzo；需同时考虑模型、导入、输出和编辑器 |
| 中 | 新字段导入再导出 | 当前导入器忽略未知键；未建模的新配置在结构化往返中有丢失风险 |
| 低 | 自定义 DNS | 有 Magic DNS 开关，但没有新版 DNS zone/record 模型与编辑器 |
| 低 | `tld_dns_zone` | main 标记 deprecated，但仍支持；不应直接当作已删除字段 |
| 低 | relay whitelist | 应用已输出 `relay_network_whitelist`，无需照搬 Magisk 示例的重命名 |
| 行为变化 | STUN 默认值 | 未显式覆盖时，Core 新 TCP/TCP IPv6 默认值可能改变连接行为 |

涉及的应用文件：

- `app/src/main/java/cc/ptoe/easytier/compose/data/EasyTierModels.kt`
- `app/src/main/java/cc/ptoe/easytier/compose/core/TomlConfigBuilder.kt`
- `app/src/main/java/cc/ptoe/easytier/compose/core/TomlProfileImporter.kt`
- `app/src/main/java/cc/ptoe/easytier/compose/core/ProfileValidator.kt`
- `app/src/main/java/cc/ptoe/easytier/compose/ui/screens/ProfileEditorScreen.kt`

迁移顺序建议：先处理 VPN Portal 的 CIDR 兼容问题；再决定 DHCPv6、DNS、Lzo、新 flags 的产品支持范围。新增配置能力时，需要一并覆盖持久化模型、导入、输出、校验和 UI，避免只修改 builder。

## 四、审查与验证记录

本次属于只读 diff 审查及文档整理，没有修改 Core 或 Android 应用代码，也未运行构建和单元测试。

审查依据：

- 子模块分支、HEAD 与工作区状态。
- `git merge-base HEAD main` 确认提交关系。
- `git diff HEAD main` 和 `git diff --name-status HEAD main`。
- 对 main 侧配置 schema、解析、持久化实现和既有测试源码的静态检查。
- 对当前 Compose 应用相关模型、builder 和校验路径的静态检查。

阅读 main 中的测试源码不等于运行这些测试；本文的兼容性风险也不表示已经用新版预构建 JNI 实测。后续分支移动后，应使用本文记录的固定提交范围复查。

## 五、Android 表单适配

Compose 应用已为以下配置补齐模型、全局覆盖、TOML 导入导出及编辑入口：

- IPv4 DHCP CIDR、IPv6 DHCP 开关及 CIDR；启用 DHCP 的地址族不再同时输出静态地址。
- 自定义 DNS domain、zone origin、zone TTL、记录类型、记录值及记录 TTL。
- `prefer_peer_relay`、三个 UDP FEC 开关及 `Lzo` 压缩。
- VPN Portal 的 `enabled` 与客户端 CIDR 校验；新生成的默认客户端使用 `/32`，已有无前缀地址需要用户按实际网络补充前缀，不自动猜测。

上述适配不把管理 API 的 `enable_manual_routes` 当成 TOML 字段，也不替换 `tld_dns_zone` 的兼容行为。DNS 记录和 FEC 等核心语义仍由原生配置解析器校验。

应用仍加载 `app/src/main/jniLibs/<abi>/libeasytier_android_jni.so`，不会通过 Gradle 编译子模块。使用新增字段前必须部署支持这些字段的 JNI 预构建库；仅更新子模块不能升级应用内的核心。
