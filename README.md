# SESTK — Secure-Element eSTK VoWiFi

基于 [miuiadmin/sestk-vowifi](https://github.com/miuiadmin/sestk-vowifi)（`v2.3.0-sestk.2`）与 [GoodBoyboy666/OpenVoWiFi](https://github.com/GoodBoyboy666/OpenVoWiFi)（MIT）继续演进的个人维护分支：免 root、纯用户态 Android VoWiFi 客户端，支持通过手机卡槽 OMAPI 或 **USB OTG CCID 读卡器**直接调用 SIM/eUICC 硬件 EAP-AKA 鉴权。

> SESTK = **S**ecure-**E**lement + **eSTK**：把安全元素（SIM/eUICC）里的 EAP-AKA 钥匙，用在你自己的用户态 VoWiFi 隧道上。

## 本分支新增能力（v2.4.0）

- **完整 USIM/ISIM AID 发现与 Shizuku 一键读取**：支持内置 16 字节 3GPP/SM-DP+ USIM AID 目录回退、按 OMAPI 读卡器缓存上次命中的 AID、高级设置自定义完整 AID，以及可选 Shizuku 一键从 `TelephonyDebugService` 读取完整 AID（免 root、免电脑读卡器）。
- **USB OTG CCID 读卡器直连与 USAT 切号**：实现标准 USB Smart Card Class（CCID Rev 1.1, class `0x0B`，支持 T=0/T=1）协议栈，无需 OMAPI 或 ARA-M 规则即可通过 OTG 直连 ESTKme-RED 等通用读卡器完成 VoWiFi 鉴权，并支持 Channel 0 五步 USAT 归属 IMSI 切号、热插拔状态检测与 Android USB 权限自动衔接。
- **SOCKS5 UDP 代理与远端域名直传**：IKEv2、ePDG DNS 与 ESP-in-UDP 支持经 RFC 1928/1929 SOCKS5 UDP ASSOCIATE 转发以绕开本机 TUN fake-ip 干扰；支持 `host:port` / IPv6 / `socks5://` / `socks5h://` 统一解析、远端域名直传（`ATYP=0x03 DOMAINNAME`）以及配置页内联 UDP 连通性与延迟探测。
- **在线体验与隧道稳定性加固**：从 IMS `P-Associated-URI` 与 `EF_MSISDN` 解析并展示在线号码（不暴露原始 IMSI）；加固反向被动 TCP（SYN 重传、乱序缓冲、FIN 延迟与 FIN+ACK）与内层 SIP IPsec SA 路由，及时清理已关闭 TCP 接收缓冲。
- **Liquid Glass 界面重构**：全新的轻透液态琉璃日夜主题（深色 Graphite Jade），重构浮动玻璃底栏以及短信、拨号、配置、日志与通话覆盖界面。

## 快速启用

### 方式一：手机卡槽 OMAPI（eSTK.me 等支持自定义 ARA-M 的卡）
1. 使用自己的签名证书对 Release 未签名 APK 签名并安装（同一签名升级时无需重写 ARA-M）
2. 手机 SIM 工具箱 → **eSTK.ME → Settings → ARA-M SHA-1**，填入应用内「配置 → 卡侧开通与签名指纹」展示的证书 SHA-1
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
- 诊断日志自动脱敏（隐藏号码、IMSI、代理凭证与认证数据）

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

推送 `v*.*.*` 格式的 Git tag（或在 Actions 页手动运行 `Build & Draft Release`）会触发 [release.yml](.github/workflows/release.yml) 运行单测、构建 Release APK 并生成 Draft Release。工作流采用 `build` 与 `release` 双 Job 隔离签名：

- 配置仓库 Secrets `SIGNING_KEYSTORE_B64`、`SIGNING_STOREPASS`、`SIGNING_KEY_ALIAS`（可选 `SIGNING_KEYPASS`、`SIGNING_EXPECT_CERT_SHA1`）后，自动使用 `zipalign` + `apksigner` 输出已签名 `*-signed.apk` 并在 Release 说明中附带证书 SHA-1。
- 未配置签名 Secrets 时自动回退输出未签名 `*-unsigned.apk`。

## License
MIT（继承自上游，见 [LICENSE](LICENSE)）。上游版权 © 2026 一派狐言；SESTK 定制基线源自 [miuiadmin/sestk-vowifi](https://github.com/miuiadmin/sestk-vowifi)。
