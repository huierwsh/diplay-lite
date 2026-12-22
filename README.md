# DiPlay Lite（中文社区维护分支）

为老款及各平台安卓车机（API 16+）提供有线及无线 CarPlay 的社区适配版，
基于 [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) 及
[shilapi/xcertplay](https://github.com/shilapi/xcertplay) 接收器基础独立演化，
DiAuto 风格界面。上游署名、许可与移植溯源详见
[第三方声明](docs/THIRD_PARTY_NOTICES.md)（含 JmDNS、Bouncy Castle 与 DiAuto 的 AGPL 文本）。

**下载**：最新发行包见 [Gitee Releases](https://gitee.com/wangliunian/diplay-lite/releases)，安装即用，无需自行编译（源码编译说明见下文）。

## 本仓库说明（个人定制分支）

本仓库是上述上游的个人定制副本，用于 AC8227L（AutoChips AC8227L，四核 Cortex-A7，Android 4.2.2 / API 17，1024×600）后装车机的长期自用维护，分支与版本关系如下：

| 分支 | 版本 | 说明 |
|---|---|---|
| `main` | 1.7.8-vc347.001 | 当前主线：上游 vc347（1.7.8）+ 两条本地补丁 |
| `vc347` | 1.7.8-vc347.001 | 与 `main` 指向同一提交，编译主线 |
| `vc339` | 1.7.6-vc339.002 | 旧基线（上游 vc339），保留用于回溯对比 |

本地补丁只剩两条，均可对照上游查看差异：

1. **连接前热点自检**：`BootReceiver.ensureHotspotForConnect()`，在发起 CarPlay 连接前确保车机热点已就绪（上游原实现只在开机广播里开一次热点；上游 vc344 新增的是"会话中热点掉了自愈"，两者互补）。
2. **悬浮球显隐**：CarPlay 出画时隐藏悬浮球，仅在主界面/设置等 UI 页显示，返回键仍可亮出面板。

已移除的本地改动：早期"AC8227L 厂商 AAC 解码器创建即失败 → 强制软解优先"补丁，自上游 vc345（1.7.7）起由上游实现覆盖（厂商组件先试、失败后自动回落软解，并带假成功探测与 30 分钟记忆），本地不再需要。

版本号编码规则为「上游大版本 + 三位本地小版本」，例如 `1.7.8-vc347.001` 对应 `versionCode 347001`。

## 免责声明

**定位**：本项目为独立社区修改版，按**非商业**方式维护，仅供个人研究、车友交流与
兼容性维护，不提供商业销售、付费授权或商业技术支持。该定位不改变原代码许可证
赋予的权利；素材另有许可限制的，须单独符合相应条款，不能仅凭代码的 GPL 许可
忽略素材限制。

**许可与署名**：

| 内容 | 适用说明 |
|---|---|
| 接收器及相应衍生代码 | 保留上游 [GPL-3.0](LICENSE) 及原有通知；GPL 本身允许商业使用与收费分发，同时要求履行相应义务，本分支不为其新增“禁止商用”条款 |
| DiAuto 衍生界面风格 | 上游界面基础为 DiAuto（AGPL-3.0），分发修改版须保留相应声明 |
| Opus 编解码器 | BSD 许可 |
| CarPlay、iPhone 名称与图标，各车厂品牌名称与图标 | 权利归各自权利人；代码许可证不自动授予品牌、标识或其他素材的使用许可 |

上游项目与原作者保留完整署名。本分支不代表上游作者或任何厂商的官方版本。

**商标与品牌**：CarPlay、iPhone、iPad、Apple 为 Apple Inc. 的商标；各汽车品牌名称
与图标（比亚迪、吉利、欧拉/哈弗、奇瑞等）归各自权利人所有，仅供车主个性化识别。
本项目与 Apple、各车厂、上游作者无任何隶属或官方支持关系，亦不构成任何背书。

**实验性配件身份**：本项目**不是 Apple 认证产品**。所用实验性 CarPlay 配件身份从公开
第三方固件提取而来，未来 iOS 更新随时可能使其失效。

**本仓库不包含任何认证私钥与 Android 签名密钥**：`identity.pk8` / `certificate.p7b`
已被明确排除（见 `.gitignore`），并由 CI 强制拦截——`.github/workflows/android.yml`
第一步即运行 `scripts/check_public_tree.py`，任何私钥、凭证或打包产物进入索引都会让
构建直接失败。本地亦可直接执行该脚本做提交前自检。

**运行期身份资产的获取**：源码树与 git 历史中不含上述两个文件；本仓库的 Release 附件（如
[vc339.002](https://github.com/huierwsh/diplay-lite/releases/tag/vc339.002)）另行提供了
`identity.pk8` 与 `certificate.p7b`，仅供自行出包时下载使用，不要把它们提交回源码树。

**发行包已提供，日常使用无需自行编译**：每版发行 APK 在 Gitee 开源仓
[Releases](https://gitee.com/wangliunian/diplay-lite/releases) 提供，包内已含实验性
CarPlay 配件身份，可直接安装使用；源码仓与源码包不包含任何身份资产。

**自行出包才需自行准备运行时身份资产**，构建期注入，不随源码流转：

- 默认来源：仓库根下的私有目录 `auth/offline-mfi/`（内含 `identity.pk8`、`certificate.p7b`）；
- 也可用环境变量 `DIPLAY_IDENTITY_DIR` 指向自有目录覆盖（CI / 换机时更方便）；
- 两者皆无时按「纯源码环境」继续构建（代码仍可正常编译），产出 APK 不含身份资产，
  因而无法通过 CarPlay 认证，构建日志会给出身份资产缺失提醒。

身份资产只允许上述两个文件名，缺一即报错；请自行妥善保管，**切勿提交到任何版本
仓库**（含私有仓与 fork）。自行编译与使用由用户自行承担合规责任。

**无担保与行车安全**：软件按“现状”提供，不附任何明示或默示担保。安装与使用风险
由用户自担。车机属于行车相关设备——**驾驶中请勿操作或配置本应用**，并遵守当地
法律法规。

**设备修改与诊断数据**：部分功能（特定平台的有线 CarPlay、adb 自举、NCM 解绑守护
等）依赖**修改用户自有车机的系统**（root/adb），可能导致失去保修甚至设备变砖，后果
完全由用户自行承担。诊断日志仅在用户**主动触发上传**时才会离开设备；日志上传凭据
由构建时注入，绝不入库。

**签名与覆盖安装**：个人重新编译的 APK 签名通常不同，不能直接覆盖既有签名的
安装包（需卸载重装，设置不保留）。

## 致谢

- [DiPlay / shihabal3amri](https://github.com/shihabal3amri/DiPlay)：直接上游。
- [xcertplay / shilapi](https://github.com/shilapi/xcertplay)：CarPlay 接收器基础。
- [DiAuto](https://github.com/shihabal3amri/DiAuto)：界面风格基础。
- 原项目贡献者及参与实车测试的车友。

原始许可、署名和第三方通知见 [LICENSE](LICENSE)。

---

> 以下内容为上游项目原说明，予以保留以供参考。

**为兼容的安卓车机提供 CarPlay。** 支持有线与无线，沿用 DiAuto 风格的界面。独立应用：`com.shihab.diplay`。

[下载与官网](https://shihabal3amri.github.io/DiPlay/) · [发行版](https://github.com/shihabal3amri/DiPlay/releases/tag/v0.2.0) · [反馈问题](https://github.com/shihabal3amri/DiPlay/issues/new/choose)

本产品**不是 Apple 认证产品**。APK 内置的实验性配件身份来自公开的 Carlinkit 固件，并非为 DiPlay 新申请的 MFi 身份。内置私钥可被提取。未来 iOS 更新后是否仍被接受、跨车机的可靠性、以及该身份是否适合公开分发，均无定论。本次发布旨在邀请社区测试，不构成通用兼容性保证。

## 文档

- [安装与连接](docs/INSTALL.md)
- [兼容性与排障](docs/COMPATIBILITY.md)
- [隐私与诊断报告](docs/PRIVACY.md)
- [从源码编译](docs/BUILD.md)
- [验证记录](docs/VALIDATION.md)
- [更新日志](CHANGELOG.md)
- [致谢与许可](docs/THIRD_PARTY_NOTICES.md)

## 来源与致谢

基于 [xcertplay](https://github.com/shilapi/xcertplay)，GPL-3.0。主界面/设置界面与官网改编自 [DiAuto](https://github.com/shihabal3amri/DiAuto)，AGPL-3.0，该许可证文本收录于 `docs/licenses`。分发修改版时请保留上述声明。CarPlay 及其图标归 Apple Inc. 所有；本项目与 Apple、比亚迪无隶属或背书关系。

本仓库起始于一份干净的公开源码快照。本地研究资料、测试者报告与发行签名私钥均已排除。每个发行版都随附与 APK 对应的完整源码；实验性运行时身份资产在构建说明与声明中单独描述。

## 本地发行打包

发行 APK 有意内置实验性配件身份。Git 仓库与源码包排除全部配件密钥与 Android 签名密钥；测试在运行期生成合成身份。源码/CI 构建默认不含运行时身份资产。本地发行构建需显式指定外部资产目录。一旦公开发布 APK，其内置身份即可被提取；本地编译并不能为该身份的保密性提供保障。
