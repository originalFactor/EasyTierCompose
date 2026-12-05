<div align="center">

# EasyTier Compose

让 Android 设备轻松加入 EasyTier 去中心化虚拟网络。

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-7.0%2B-green.svg)](#安装)
[![Download](https://img.shields.io/github/v/release/originalFactor/EasyTierCompose?label=下载)](https://github.com/originalFactor/EasyTierCompose/releases)

[下载应用](https://github.com/originalFactor/EasyTierCompose/releases) · [报告问题（酷安）](https://www.coolapk.com/feed/73073722) · [参与贡献](CONTRIBUTING.md)

</div>

<details>
<summary>目录</summary>

- [关于项目](#关于项目)
- [功能特性](#功能特性)
- [界面截图](#界面截图)
- [安装](#安装)
- [快速上手](#快速上手)
- [参与贡献](#参与贡献)
- [许可证](#许可证)
- [致谢与相关链接](#致谢与相关链接)

</details>

## 关于项目

EasyTier Compose 是 [EasyTier](https://github.com/ECSDevs/EasyTier) 的 Android 客户端，提供配置管理、网络连接和节点状态查看。
无需 root 即可使用系统 VPN 模式；已 root 的设备也可以选择 Root 模式。

## 功能特性

- **多配置管理** — 创建、编辑和切换本地配置与配置服务器配置，支持 TOML 文件导入和本地配置导出。
- **灵活的连接方式** — 支持免 root 的 VPN Service、需要 root 的 Root 模式，以及不创建虚拟网卡的 No TUN 选项。
- **配置服务器** — 通过配置服务器集中管理网络，减少逐台设备配置的工作。[查看使用说明](docs/CONFIG_SERVER.md)
- **可视化配置** — 通过表单设置网络、对等节点、子网代理、端口转发等选项。
- **网络状态一目了然** — 查看连接状态、虚拟 IP、节点信息、延迟、丢包率及直连或中继情况。
- **Magic DNS** — 支持 EasyTier 内置 DNS，方便通过名称访问网络中的设备。
- **适配手机与平板** — 自适应界面布局，方便在不同尺寸的屏幕上使用。

## 界面截图

<table>
  <tr>
    <th width="50%">网络概览</th>
    <th width="50%">配置管理</th>
  </tr>
  <tr>
    <td><img src="docs/dashboard.png" alt="网络概览：连接状态与网络信息"></td>
    <td><img src="docs/profiles.png" alt="配置管理：保存与切换网络配置"></td>
  </tr>
  <tr>
    <th>节点列表</th>
    <th>应用设置</th>
  </tr>
  <tr>
    <td><img src="docs/peers.png" alt="节点列表：查看网络中的对等节点"></td>
    <td><img src="docs/settings.png" alt="应用设置：连接模式与全局选项"></td>
  </tr>
</table>

## 安装

1. 准备 Android 7.0 或更高版本的设备。
2. 前往 [Releases](https://github.com/originalFactor/EasyTierCompose/releases)，下载与设备架构匹配的 APK：
   - **arm64-v8a**：64 位 ARM 设备。
   - **x86_64**：64 位 x86 设备或对应架构的模拟器。
3. 在 Android 上打开 APK，按系统提示允许安装。

VPN Service 模式不需要 root；Root 模式需要设备已 root，并向应用授予 root 权限。
如需从源码构建，请阅读[贡献指南](CONTRIBUTING.md)。

## 快速上手

### 1. 添加网络配置

打开配置页，点击右下角的 **+**，选择适合你的方式：

- **手动创建**：填写网络名称、网络密钥及对等节点地址等信息。加入已有网络时，请使用该网络提供的配置。
- **导入 TOML 文件**：从本地文件导入，确认内容后保存。
- **配置服务器**：创建独立的配置服务器配置，填写名称和包含令牌的服务器地址后保存。连接后在 Web 控制台为设备分配网络。详见[配置服务器使用说明](docs/CONFIG_SERVER.md)。

> 配置服务器模式下，网络设置由服务器管理，不支持导出为本地 TOML；当前每台客户端仅支持分配一个网络。

### 2. 选择连接模式

在设置页选择 **VPN Service** 或 **Root**。只有在明确不需要虚拟网卡时才启用 **No TUN**。

### 3. 连接并查看状态

选择要使用的配置，在概览页点击连接，并按提示完成 VPN 或 root 授权。
连接后可在概览页查看虚拟 IP 和网络状态，在节点页查看其他设备的连接情况；不再使用时点击断开连接。

运行中的配置不能编辑、删除或切换连接模式，请先断开连接。

### 4. 快捷设置开关

下拉系统快捷设置，点击编辑，将 **EasyTier** 磁贴拖入面板。
未连接时点击会在后台连接当前选中的已保存配置，已连接时直接断开，不会例行打开主界面。首次 VPN 授权需要打开应用显示系统授权框；Root 按需显示 root 管理器授权框；没有配置时请先在应用内添加配置。
锁屏时需先解锁；启动、停止期间忽略重复点击。只有运行时真正就绪后磁贴才点亮，Android 10 及以上还显示状态副标题。
Root 守护进程独立于应用进程运行。应用进程重建后，展开快捷设置会通过 libsu daemon 绑定重新查询真实运行状态；已有实例运行时磁贴恢复点亮，断开操作停止该实例。绑定可能启动 root helper 或申请 root 权限，但状态恢复不会启动或重启隧道，也不依赖持久化的运行标志。没有 Root 配置时不进行 Root 恢复；查询失败显示不可用，不伪报已断开。
划掉应用任务或系统回收进程不等于 Android“强行停止”。强行停止后，系统可能不再绑定磁贴，需先手动打开应用解除停止状态；不保证这时磁贴继续刷新。

## 参与贡献

欢迎报告问题、提出功能建议、改进文档或提交代码。
请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)，其中包含开发环境、源码构建、架构说明、测试方法和开发约定。

> **问题反馈首选酷安**：GitHub 通知可能遗漏，建议在[酷安帖子](https://www.coolapk.com/feed/73073722)的评论区提交问题。
> 也可在 [Twitter @Cat09MeowO](https://twitter.com/Cat09MeowO) 最新 EasyTierCompose 帖子的评论区反馈；受 Twitter 反垃圾机制影响，评论可能不可见，因此更推荐酷安。

反馈问题时，请说明应用版本、Android 版本、连接模式及复现步骤；不要公开网络密钥、配置服务器令牌或其他敏感信息。

## 许可证

Copyright (C) 2026 EasyTier Compose Contributors.

本项目基于 [GNU General Public License v3 或更新版本](LICENSE) 发布。
EasyTier 核心使用 [LGPLv3 许可证](EasyTier-Core/LICENSE)，重新分发或修改核心时需遵守其许可条款。

## 致谢与相关链接

- [EasyTier](https://github.com/ECSDevs/EasyTier) — 本应用使用的去中心化虚拟网络核心。
- [EasyTier 官方文档](https://easytier.cn/en/) — 网络配置与功能说明。
- [EasyTier Web 控制台](https://easytier.cn/web) — 配置服务器的网络管理入口。
- [Best-README-Template](https://github.com/othneildrew/Best-README-Template) — README 结构参考。
