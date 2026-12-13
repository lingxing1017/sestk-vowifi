# SESTK 知识库

社区里关于「可移动 eSIM + OMAPI + 免 root VoWiFi」的资料极其分散，很多坑只有踩过的人知道。
本目录把调研过程、实测记录、踩坑结论沉淀在这里，按主题归档，方便后来者检索避坑。

## 目录

| 文档 | 内容 |
|---|---|
| [01-estkme-ara-m.md](01-estkme-ara-m.md) | ARA-M 是什么、各卡厂商生态对比、**eSTK.me 卡写 ARA-M 全流程**（实测） |
| [02-omapi-diagnostics.md](02-omapi-diagnostics.md) | 应用内诊断输出逐字段解读：怎么判断卡/手机/签名哪一环出的问题 |
| [03-troubleshooting.md](03-troubleshooting.md) | 建链阶段故障排查：**fake-ip 代理劫持 ePDG**（高频坑）、UDP 500/4500、运营商前提 |
| [04-research-sources.md](04-research-sources.md) | 资料源目录：全网稀缺资料的原始出处与链接 |
| [05-field-records.md](05-field-records.md) | 实测记录：设备/卡/运营商组合的真实结果 |
| [06-log-glossary.md](06-log-glossary.md) | 日志代号速查表：每个状态码/标签/字段的规范出处与含义（对照 TS/RFC 原文核对） |
| [07-voxi-billing.md](07-voxi-billing.md) | VOXI 英国国际费率、蜂窝漫游和实测对账（官网截图与 PDF 原件） |
| [08-sestk-release.md](08-sestk-release.md) | SESTK VoWiFi 2.3.0-sestk.2：升级、定制功能与真机复测 |

## 验证状态（2026-12-13 实收官）

**OPPO PME110（ColorOS/Android 17）+ eSTK.me + Vodafone UK(VOXI)**：
ePDG 隧道 / EAP-AKA / IMS 注册 / 收发短信 / 接听与主叫电话 **六项全通**，
详见 [05-field-records.md](05-field-records.md) 记录 001–006。

## 一句话路径

```
手机支持 OMAPI → 自签 APK → 卡的 STK 菜单写入证书 SHA-1 → 刷缓存 → 诊断全绿 → 别开 TUN 代理 → 上线
```
