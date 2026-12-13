# ARA-M 与 eSTK.me 卡访问控制

> 本文是全网少有的把「安卓 OMAPI 访问控制 → 卡内 ARA-M → eSTK.me 自定义」整条链讲透的资料。
> 结论部分来自真机实测（见 [05-field-records.md](05-field-records.md)）。

## 1. ARA-M 是什么

ARA-M（Access Rule Application - Master）是智能卡上的一个**访问规则表 applet**
（AID `A00000015141434C00`，GlobalPlatform Secure Element Access Control 规范）。

安卓的 OMAPI（`android.se.omapi`）在应用请求打开逻辑通道时，流程是：

```
App → SEService.openLogicalChannel(AID)
    → 系统 AccessControlEnforcer 取卡内 ARA-M 规则
    → 规则里有「App 签名证书 SHA-1」且放行该 AID → 放行
    → 规则没命中 → 默认拒绝：SecurityException "no APDU access allowed"
```

**校验对象是 APK 签名证书的 SHA-1，与应用包名无关。**
这就是为什么上游只发 unsigned APK——签名自由度留给用户，代价是用户要自己把哈希写进卡。

诊断报 `no APDU access allowed` ≠ 手机不支持 OMAPI，只说明**哈希没命中**。

## 2. 可移动 eSIM 生态对比（谁家的卡能自定义 ARA-M）

来自社区实测整理（出处见 [04-research-sources.md](04-research-sources.md)）：

| 卡 | 出厂 ARA-M | 能否自定义 | 私钥可得性 |
|---|---|---|---|
| **eSTK.me** | EasyEUICC 官方 `2a2fa878…4afa` | **✅ 唯一支持**（STK 菜单写入） | 官方密钥不公开，但无所谓——自己签自己写 |
| 5ber | 官方两条（商店/官网渠道各一） | ❌ | 不可 |
| 9eSIM v2 | 官方 + EasyEUICC | ❌ | **官方社区 Key 公开可下载** |
| Sakura SIM v2 | 官方 + EasyEUICC + ShiinaSekiu | ❌ | 官方与 ShiinaSekiu Key 公开 |
| Plan B | 官方 | ❌ | 不可 |
| 蚊子 E 系列 | 官方 + 社区 | ❌ | 未公开 |
| 9eSIM v1 / Sakura v1 / 蚊子 S1 | 无 ARA-M | ❌（仅读卡器） | — |

结论：**想要「用自己的签名 + 免 root + 不用读卡器」，eSTK.me 是当前唯一选择。**
其他卡要么求厂商 Key 签名，要么走 root 的 SE Bypass。

### eSTK.me 型号差异

| SKU | 自定义 ARA-M |
|---|---|
| AIR / ECO Lite (2024) | ❌ 仅 EasyEUICC 官方管理 |
| DRO / ESS / MEG (2025) | ✅ |
| ECO (2024) | ✅ |

STK 菜单 `About` 里可查固件版本。DRO/ESS/MEG/ECO 的官方说明均保留「设置第三方软件 ARA-M」功能。

## 3. eSTK.me 写 ARA-M 实测全流程

### 3.1 找到菜单入口（三个入口任选）

1. **系统 SIM 工具箱**：桌面/抽屉找「SIM 卡应用」（各家名字不同：SIM Toolkit / SIM卡应用）。
   ColorOS/原生安卓插卡后自动出现。
2. **ESTKme 管理 App**：首页 → SIM 卡槽（设备内置）→ **「启动 STK 菜单」** 按钮。
   若提示「此设备不支持 STK 菜单」，去 App 设置 → Slot Config → STK 手动选绑定的 Activity。
3. **菜单结构**（2024 ECO 固件实测，2025 新卡保留）：

```
eSTK.ME
├── Profiles        # eSIM 管理
├── Remote LPA      # Cloud Enhance
├── Tools           # ByPass STK Menu / Reboot / Factory Reset
├── Settings
│   ├── ARA-M SHA-1     ← 目标在这
│   ├── Remote LPA …
│   ├── Virtual EID …
│   ├── ATR Mode / ISD-R Mode / ECASA Mode / MOTD Mode
│   └── Suppress CLA Chaining
├── SE Info
└── About
```

### 3.2 写入（实测细节）

- 路径：**Settings → ARA-M SHA-1**
- 卡里**预置了若干哈希槽位**：实测前几条是官方的（EasyEUICC 等），**最后两条是全 `0` 的空槽**
- 选一个空槽（如 `0000…0000`），**输入替换为你的证书 SHA-1**（40 位十六进制，大小写不敏感）
- 官方已有条目不动，多条并存

本仓库发布件固定签名证书：

```
SHA-1   : C9D8C1DF03960EA53DAAF8D25E6FDA27B4E893B5
SHA-256 : EEAB2A287998501EBCABFD965FAB7E98E4C0016D01E2E0B209CCBC9121497E2D
```

**本仓库所有版本共用同一把密钥，卡上写一次，永久有效。**

### 3.3 让安卓重新读规则（关键，容易漏）

安卓 OMAPI 的访问规则**有缓存**。写完 ARA-M 若仍被拦：

- 开关一次飞行模式（SIM 重新初始化，规则重读）
- 或直接重启手机

### 3.4 常见坑

| 症状 | 原因 | 解法 |
|---|---|---|
| 打开的不是 eSTK.ME 菜单（空白/运营商菜单） | 卡上 `Tools → ByPass STK Menu` 被开启，直通了 Profile 自己的 STK | 重启手机/飞行模式，eSTK.me 菜单自动回来 |
| ESTKme App 里找不到 ARA-M 设置 | **找错地方**：管理 App（`me.estk.lpa`，Flutter LPA）只有 Profile 管理，没有 ARA-M 功能 | ARA-M 在卡的 STK 菜单，不在 App |
| 菜单里没有 ARA-M SHA-1 | 卡是 AIR/ECO Lite | 换卡或买授权升级 |
| 写完还是 `no APDU access allowed` | 规则缓存 | 飞行模式/重启 |

## 4. 为什么不用 EasyEUICC 官方哈希签

eSTK.me 出厂放行的 EasyEUICC 哈希（`2a2fa878…4afa`）来自 OpenEUICC 项目的官方签名密钥。
该密钥**明确不提供任何代签/委托签名**（原文见 estkme-group/openeuicc `docs/ARA-M.md`），
且有效期到 2043 年。所以第三方应用（含本仓库）一律走「自己签 + 自己写哈希」路线。
