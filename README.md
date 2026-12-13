# SESTK — Secure-Element eSTK VoWiFi

基于 [GoodBoyboy666/OpenVoWiFi](https://github.com/GoodBoyboy666/OpenVoWiFi)（MIT）的 **eSTK.me 定制版**：免 root、纯用户态的 Android VoWiFi 客户端，配合支持自定义 ARA-M 的 **eSTK.me 可插拔 eSIM** 使用。

> SESTK = **S**ecure-**E**lement + **eSTK**：把安全元素（SIM/eUICC）里的 EAP-AKA 钥匙，用在你自己的用户态 VoWiFi 隧道上。

## 与上游的差异
- 应用品牌更名 **SESTK**（applicationId `me.sestk.vowifi`，可与上游版共存）
- 使用**本仓库自己的签名密钥**发布 APK —— 把签名证书 SHA-1 写入 eSTK.me 卡的 ARA-M 即可用
- 其余功能与上游 v2.3.0 完全一致（IKEv2/ePDG、EAP-AKA(A')、SMS over IMS、AMR-WB 语音）

## eSTK.me 卡上启用（两步）
1. 安装本仓库 Release 里的 APK（已签名）
2. 手机 SIM 工具箱 → **eSTK.ME → Settings → ARA-M SHA-1**，添加当前版本的签名证书 SHA-1（见 Release 说明；本仓库所有版本共用同一把签名密钥，写一次即可）

⚠️ **上线前把手机 TUN 代理关掉或给 `+.3gppnetwork.org` 配直连**——fake-ip 会把 ePDG 域名劫持成 198.18.x.x，IKE 建链必超时。详见 [docs/03-troubleshooting.md](docs/03-troubleshooting.md)。

前提：
- 设备 Android 9+ 且 OMAPI 未被 ROM 阉割（应用内「配置 → SIM / OMAPI 诊断」可直接检测）
- 运营商已开通 VoWiFi，且 eSIM profile 状态正常
- 卡侧 USIM AUTHENTICATE（EAP-AKA）通道可用（诊断页会实测）

## 📚 知识库（docs/）
本仓库带一套完整知识库，把全网稀缺的调研资料沉淀成文档，方便避坑：
- [01-estkme-ara-m.md](docs/01-estkme-ara-m.md) — ARA-M 机制、各卡生态对比、eSTK.me 写入实测全流程
- [02-omapi-diagnostics.md](docs/02-omapi-diagnostics.md) — 诊断输出逐字段解读
- [03-troubleshooting.md](docs/03-troubleshooting.md) — fake-ip 劫持 ePDG 等建链故障排查
- [04-research-sources.md](docs/04-research-sources.md) — 资料源目录（全网出处归档）
- [05-field-records.md](docs/05-field-records.md) — 实测记录

## 上游能力（引用自 OpenVoWiFi）
- 纯用户态 ePDG IKEv2 隧道 + EAP-AKA / EAP-AKA'（卡内硬件鉴权）
- 用户态 ESP / IP / UDP / TCP / 内层 SIP IPsec，不占用系统 VPN
- 完整 SMS over IMS（中英文、超长拼接、送达回执）
- 应用内语音通话（AMR-WB/NB、G.711、DTMF、彩铃）

## 构建
```bash
./gradlew assembleRelease
# 用自己的 keystore 签名后即为发布件；签名密钥不进仓库
```

## License
MIT（继承自上游，见 `LICENSE`）。上游版权 © 2026 一派狐言。
