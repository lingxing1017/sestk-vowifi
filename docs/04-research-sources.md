# 资料源目录

这条链路上的公开资料极少且极散。以下是我们调研时用到的全部一手出处，按主题归档，
后人按图索骥即可，不必再全网翻一遍。

## 上游项目

- **OpenVoWiFi**（本项目上游）
  - 仓库：https://github.com/GoodBoyboy666/OpenVoWiFi
  - Release（unsigned APK）：https://github.com/GoodBoyboy666/OpenVoWiFi/releases
  - Issue #1（v2.3.0 安全与稳定性问题清单，含 IKEv2 校验缺失定位）：https://github.com/GoodBoyboy666/OpenVoWiFi/issues/1
  - 原始讨论帖：linux.do（OpenVoWiFi 作者发布帖，需登录）

## ARA-M 机制与卡生态

- **蚊子玩卡《ARA-M 是什么》**（各卡 ARA-M 哈希总表、社区 Key 分发、"只有 estk 可以自定义 aram" 的出处）
  https://www.nodeseek.com/post-184208-1
- **OpenEUICC 官方 ARA-M 文档**（EasyEUICC 签名密钥哈希 `2A2FA878…4AFA`、
  「不提供任何代签」政策原文）
  https://github.com/estkme-group/openeuicc/blob/master/docs/ARA-M.md
- 安卓 UICC Carrier Privileges（ARA-C/ARA-M 在安卓中的处理）
  https://source.android.com/docs/core/connect/uicc#rules_on_uicc

## eSTK.me 官方

- 商店/下载中心（管理 App、COS 固件）：https://store.estk.me/downloads
- 官方博客（**Applet 侧载 = SSD Key 申请流程**，弃保后可视作 Java Card 3 用 GlobalPlatformPro 管理）
  https://blog.estk.me/zh/posts/apply-for-applet-sideload/
- 官方博客（COS 6.3.x 更新说明）：https://blog.estk.me/zh/posts/whats-new-cos-6-3-x/
- 官方上手手册：https://start.estk.me/
- GitHub 组织（lpac / openeuicc 镜像 / rlpa-server）：https://github.com/estkme-group

## eSTK.me 深度评测（STK 菜单结构出处）

- **回声 iecho.cc《eSTK.me: 下一代可插拔消费者 eSIM 卡》**
  ——完整 STK 菜单树（`Settings → ARA-M SHA-1` 的出处）、Cloud Enhance、Profile Emulator
  https://iecho.cc/posts/estk-me-next-generation-removable-consumer-esim
- **冒险岛《eSTK 使用指南（2024 老版本与 2025 新版本卡）》**——SKU 矩阵
  （AIR/DRO/ESS/MEG，哪些保留自定义 ARA-M）、Fun Lab、良率
  https://wp.2008.in/2025/03/06/13095/
- **小西驿站《5ber 等替品：eSTK.me 介绍与使用指南》**——早期实测，
  「Settings → ARA-M SHA-1 添加 Infineon LPA 哈希 6fb0729d…」的出处
  https://post.cplus8.com/d/726

## 工具

- eUICC Probe（手机 OMAPI/卡槽探测）：https://github.com/CursedHardware/euicc-probe/releases
- lpac（C 语言 LPA）：https://github.com/estkme-group/lpac
- EasyEUICC 社区中文版（多签名，含 9eSIM/Sakura 社区 Key）：https://github.com/sekaiacg/openeuicc
- GlobalPlatformPro（eSTK.me SSD Key 侧载路线用）：https://github.com/martinpaljak/GlobalPlatformPro

## 排障相关

- fake-ip 网段（198.18.0.0/15）：RFC 2544 基准测试保留段，mihomo/Clash fake-ip 默认征用
  ——与 ePDG 直连冲突的原理见 [03-troubleshooting.md](03-troubleshooting.md)

> 检索技巧：这些资料 Google 直接搜标题大概率搜不到，用 `site:` 限定 + 标题关键词；
> linux.do 帖子需登录且对无头访问返回 403，用真浏览器看。

## 规范一手出处（日志代号核对用）

- **TS 24.011**（RP 层，短信 cause 码表 §8.2.5.4 与附录 E）：
  https://www.3gpp.org/ftp/Specs/archive/24_series/24.011/
- **TS 31.102**（USIM 应用，AUTHENTICATE §7.1.2 / 状态字 §7.3，'DB' 成功标签）：
  https://www.3gpp.org/ftp/Specs/archive/31_series/31.102/
- **RFC 4187** EAP-AKA（type 23、subtype 表 §11）：https://www.rfc-editor.org/rfc/rfc4187
- **RFC 5448** EAP-AKA'（type 50）：https://www.rfc-editor.org/rfc/rfc5448
- **RFC 7296** IKEv2（INVALID_KE_PAYLOAD、SA 套件）：https://www.rfc-editor.org/rfc/rfc7296
- **RFC 7296 §2.23 / RFC 3948** IKEv2 NAT 检测、UDP 4500 及 Non-ESP Marker：https://www.rfc-editor.org/rfc/rfc3948
- **RFC 7383** IKE 分片（Notify 16430）：https://www.rfc-editor.org/rfc/rfc7383
- **RFC 3310** AKAv1-MD5（IMS Digest）：https://www.rfc-editor.org/rfc/rfc3310
- **RFC 3329** Security Agreement（sec-agree）：https://www.rfc-editor.org/rfc/rfc3329
- **RFC 4867** AMR（octet-align 等）：https://www.rfc-editor.org/rfc/rfc4867
- TS 23.003（ePDG FQDN / NAI 构造）：https://www.3gpp.org/ftp/Specs/archive/23_series/23.003/
- TS 33.203（IMS IPsec，spi-c/spi-s/port-c/port-s）：https://www.3gpp.org/ftp/Specs/archive/33_series/33.203/

> 3GPP FTP 的 zip 里是 .docx，macOS `textutil -convert txt` 一键转文本再 grep，
> 核对 cause 码/状态字最快。本项目速查表（06）的每一条都按此法核过原文。

## 计费费率（VOXI）

- VOXI 官方费率页：https://www.voxi.co.uk/charges
- **Charges Basic Info v1.19 PDF**（本项目归档副本 [assets/VOXI-Charges-Basic-Info-v1.19.pdf](assets/VOXI-Charges-Basic-Info-v1.19.pdf)）：
  https://assets.ctfassets.net/49k3mgcbymb9/69rWHCyJTUFCxjbXuiOwBW/d1d35b1f8c53b75ff56486714591f887/VOXI-v5_1.19_Charges_Basic_Info_2.pdf
- 浏览器核验路径：在官方费率页展开 **International → International call, text and data charges** 查国际语音与短信；展开 **International call charge zones** 查目的地区号；在 **Roaming call and text charges** 查当地蜂窝漫游。
- [07-voxi-billing.md](07-voxi-billing.md) 归档了 2026-12-13 的 Chrome 表格截图；截图只包含公开报价，不是账户扣费记录。
- PDF 的合并单元格容易让纯文本提取错列。用官网展开后的表格交叉核对 `Calling from UK → Zone 1` 等行列，不按提取文本的视觉顺序猜价。
