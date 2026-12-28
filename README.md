# SESTK — Secure-Element eSTK VoWiFi

基于 [miuiadmin/sestk-vowifi](https://github.com/miuiadmin/sestk-vowifi)（`v2.3.0-sestk.2`）与 [GoodBoyboy666/OpenVoWiFi](https://github.com/GoodBoyboy666/OpenVoWiFi)（MIT）继续演进的个人维护分支：免 root、纯用户态 Android VoWiFi 客户端，支持通过手机卡槽 OMAPI 或 **USB OTG CCID 读卡器**直接调用 SIM/eUICC 硬件 EAP-AKA 鉴权。

> SESTK = **S**ecure-**E**lement + **eSTK**：把安全元素（SIM/eUICC）里的 EAP-AKA 钥匙，用在你自己的用户态 VoWiFi 隧道上。

## 本分支新增能力（v2.5.1）

- **自适应 RTP 抖动缓冲与平滑语音恢复**：针对跨国及 SOCKS5 代理高抖动链路重构 `RtpJitterBuffer`，目标缓冲水位按到达抖动与欠载动态在 `80~220ms` 间自适应调节（上限 `480ms`），改用单调时钟计抖动；以单帧渐进追帧（优先裁静音/低能量帧与 AMR SID/NO_DATA）替代一次性硬切，并在重预缓冲期间持续喂静音帧、对 PLC 淡出与恢复帧头做短淡入以消除咔哒声；挂断统计拆分展示 `真丢包 / 欠载补帧 / 迟到丢弃 / 平滑追帧 / 溢出丢弃 / 峰值水位`，同步提升 `EspTunnel-RX` 收包线程优先级。
- **用户态 SIP/TCP 路径自适应 MSS 与断连恢复**：按 IPv4/IPv6、内层 SIP IPsec、外层 ESP 与 SOCKS5 代理头部开销动态计算用户态 TCP 分段与通告 MSS，避免大号 SIP `MESSAGE`/`INVITE` 触发 PMTU 静默丢包；新增对端 ACK 跟踪与 `RST` 重置，SIP/TCP 超时或发包失败时自动重建连接并原字节重发同一事务（保留 `Call-ID`/`CSeq`/`Via branch` 防止重复发短信）。
- **日志抽屉流畅度与浮层手势/徽章修复**：日志抽屉移除外层 `SelectionContainer` 改为按行长按复制并合并高频追加更新，拖动向上立即暂停滚底且到底后才恢复；修复浮层触摸拦截误取消子列表拖动的问题，并收紧未读角标与胶囊行高对齐视觉原型。
- **既有核心能力（v2.5.0 / v2.4.0 基线）**：A1 紧凑 3-Tab 悬浮底栏与烟熏玻璃日志抽屉、顶栏三态单胶囊与失败提示闭环、配置页在线锁定与多 IMSI PLMN 切换、三级分级日志脱敏；完整 USIM/ISIM AID 发现与 Shizuku 一键读取、USB OTG CCID 读卡器直连与 USAT 切号、SOCKS5 UDP 代理与远端域名直传（`ATYP=0x03`）及内联延迟探测。

## 快速启用

### 方式一：手机卡槽 OMAPI（eSTK.me 等支持自定义 ARA-M 的卡）
1. 使用自己的签名证书对 Release 未签名 APK 签名并安装（同一签名升级时无需重写 ARA-M）
2. 手机 SIM 工具箱 → **eSTK.ME → Settings → ARA-M SHA-1**，填入应用内「配置 → 当前 SIM / eSIM 右上角 `🔑 签名指纹`」展示的证书 SHA-1
3. 若卡片拒绝 7 字节部分 AID 且 ROM 禁用默认 EF_DIR 通道，可在配置页使用内置回退、Shizuku 一键获取，或在高级参数中手动填写完整 AID

### 方式二：USB OTG CCID 读卡器（免 OMAPI / 免 ARA-M）
1. 开启手机 OTG，通过 USB-C 插入标准 USB CCID 读卡器（如 ESTKme-RED 等 class `0x0B` 读卡器）
2. 在配置页将读卡模式切换为 **USB OTG** 并授予 USB 访问权限，即可直接读卡、上线或执行 USAT 切号

⚠️ **网络代理提示**：使用本机 TUN 代理时，请为 `+.3gppnetwork.org` 配置直连，或在配置页启用 **SOCKS5 UDP 代理**（配合 `socks5h://` 远端域名直传可由 Clash/mihomo 等按域名分流），避免 fake-ip 导致 ePDG 建链超时。详见 [docs/03-troubleshooting.md](docs/03-troubleshooting.md)。

前提：
- 设备 Android 9+（`minSdk = 28`）
- OMAPI 模式需设备 OMAPI 未被 ROM 阉割且卡侧支持 ARA-M 授权；USB OTG 模式需设备支持 USB Host
- 运营商已开通 VoWiFi，且 SIM / eSIM profile 状态正常

## 上游既有能力
- 统一品牌 **SESTK VoWiFi**（应用标识 `me.sestk.vowifi`，可与上游 `com.furwolf.openvowifi` 共存）
- 纯用户态 ePDG IKEv2 隧道 + EAP-AKA / EAP-AKA'（卡内硬件鉴权）
- 用户态 ESP / IP / UDP / TCP / 内层 SIP IPsec，不占用系统 VPN
- 完整 SMS over IMS（中英文、超长拼接、送达回执）
- 应用内语音通话（AMR-WB/NB、G.711、DTMF、彩铃）
- 分级诊断日志脱敏（剥离密钥、代理凭证与短信正文，保留排障域名与公共 SMSC，半脱敏 IMSI/NAI）

## 📚 知识库（docs/）
- [01-estkme-ara-m.md](docs/01-estkme-ara-m.md) — ARA-M 机制、各卡生态对比、eSTK.me 写入实测全流程
- [02-omapi-diagnostics.md](docs/02-omapi-diagnostics.md) — 诊断输出逐字段解读
- [03-troubleshooting.md](docs/03-troubleshooting.md) — fake-ip 劫持 ePDG 等建链故障排查
- [04-research-sources.md](docs/04-research-sources.md) — 资料源目录（全网出处归档）
- [05-field-records.md](docs/05-field-records.md) — 实测记录
- [08-sestk-release.md](docs/08-sestk-release.md) — SESTK 2.3.0-sestk.2 历史发布说明与复测清单

## 构建与发版
本地构建依赖 **JDK 17**、**Android SDK 36** 与 Gradle Wrapper（9.5.0）：

```bash
./gradlew :app:testDebugUnitTest :app:assembleRelease
# 用自己的 keystore 签名后即可安装；签名密钥不进仓库
```

推送 `v*.*.*` 格式的 Git tag（或在 Actions 页手动运行 `Build & Release`）会触发 [release.yml](.github/workflows/release.yml) 运行单测、构建并发布 Release APK。工作流采用 `build` 与 `release` 双 Job 隔离签名：

- 配置仓库 Secrets `SIGNING_KEYSTORE_B64`、`SIGNING_STOREPASS`、`SIGNING_KEY_ALIAS`（可选 `SIGNING_KEYPASS`、`SIGNING_EXPECT_CERT_SHA1`）后，自动使用 `zipalign` + `apksigner` 输出已签名 `*-signed.apk`、附带证书 SHA-1 并直接正式发布 Release。
- 未配置签名 Secrets 时自动回退输出未签名 `*-unsigned.apk` 并保持为 Draft Release。

## License
MIT（继承自上游，见 [LICENSE](LICENSE)）。上游版权 © 2026 一派狐言；SESTK 定制基线源自 [miuiadmin/sestk-vowifi](https://github.com/miuiadmin/sestk-vowifi)。
