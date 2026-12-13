# VOXI / Vodafone UK 计费费率表

这是 **VOXI** 的标价快照，不是 SESTK 通话的账单，也不适用于 Vodafone UK 的所有套餐。
2026-12-13 在桌面 Chrome 打开 [VOXI 官方费率页](https://www.voxi.co.uk/charges)，点开
**International → International call, text and data charges**、**International call charge zones**，
并核对 **Roaming call and text charges**。同时保留 [Charges Basic Info v1.19 原件](assets/VOXI-Charges-Basic-Info-v1.19.pdf)（2025-12-18 版）。

## 中国方向速查

| 场景 | 官网标价 | 查哪一栏 |
|---|---:|---|
| 从英国拨中国 `+86` | **1p/分钟** | `Calling from UK → Zone 1`；[通话表截图](assets/voxi-uk-calls.png) |
| 从英国发短信到中国 `+86` | **24p/条** | `Texting from UK → ROW 1–4`；[短信表截图](assets/voxi-uk-sms.png) |
| 在中国走当地蜂窝网络漫游，接听电话 | **36p/分钟** | `Calling from ROW1 → Receiving call`；按官网漫游适用条件 |

**别把两种 Zone 1 混用**：国际通话的 `Zone 1` 是**目的地**，漫游的 `ROW 1` 是**使用地**；英国发往中国的短信查 `ROW 1–4`。SESTK 连上英国 ePDG 或收到 IMS `200 OK`，只说明接入成功，不说明运营商会把海外使用按英国本土计费，也不说明接听免费。

## 国际通话费率（每分钟）

| 目的地 | 从 UK 打 | 从 Zone A 打 | 从 Zone B 打 |
|---|---|---|---|
| UK | 套餐内 | 套餐内 | 套餐内 |
| Zone A（爱尔兰、冰岛、挪威等） | 套餐内 | 套餐内 | 套餐内 |
| **Zone 1（中国、美国、印度、关岛、荷属圣马丁）** | **1p** | 1p | 1p |
| Zone 2 座机 | 5p | 套餐内 | 套餐内 |
| Zone 2 手机 | 19p | 套餐内 | 套餐内 |
| Zone 3 座机 / 手机 | 5p / 20p | 5p / 20p | 5p / 20p |
| Zone 4 座机 / 手机 | 12p / 30p | 12p / 30p | 12p / 30p |
| Zone 5 | 45p | 45p | 45p |
| Zone 6 座机 / 手机 | 12p / 30p | 12p / 30p | 12p / 30p |
| Zone 7 | 45p | 45p | 45p |

`套餐内` 对应网页的 `Inclusive allowance`。使用前确认套餐有效；官网写明 Zone B 的表列价格须有适用的欧洲漫游通行证。

## 国际短信费率（每条）

| 目的地 | 从 UK 发 | 从 Zone A 发 | 从 Zone B 发 |
|---|---|---|---|
| UK / Zone A | 套餐内 | 套餐内 | 套餐内 |
| EU1 | 6p | 套餐内 | 套餐内 |
| EU2 | 24p | 套餐内 | 套餐内 |
| Channel Islands | 14p | 套餐内 | 套餐内 |
| **ROW 1–4（含中国）** | **24p** | 24p | 24p |
| Satellite | 24p | 禁止 | 禁止 |

长短信可能拆成多个计费单元；MMS 另有费率，看官网对应表。

## 中国蜂窝漫游（ROW 1）

下表是官网列出的 ROW 1 漫游标价；能否使用、是否需要通行证以及实际扣费，按当前套餐和漫游页面说明核对。

| 项目 | 标价 |
|---|---:|
| 接听电话 | **£0.36/分钟** |
| 拨英国 | £0.60/分钟 |
| 拨中国当地号码 | £0.60/分钟 |
| 发短信到英国、欧洲或 ROW 1–4 | 8p/条 |
| 数据 | 12p/MB |

## 实测与对账

- **短信**：充值通知显示余额 £5.00；一次向 `+86` 发送获得 `SIP 202 → RP-ACK` 后，观察到余额 £4.76。差额 **24p** 与单条英国发往中国的标价吻合。`RP-ACK` 证明短信中继接受了提交，不等于收件人手机的送达回执，也不是扣费凭证。
- **电话**：到账前曾出现 `403 Forbidden`、`Warning: 399 … "Credit limit reached"`；之后用户确认接听、拨出都成功。未取得逐笔用量明细，因此这次实测没有确认已接通话、未接通话或被拦尝试的扣款，也没有测出最低充值门槛。
- **没接 vs. 接通**：只响铃、未接通时，通常没有已接通的语音通话费。语音信箱代答或呼叫转移是另一种情况。`183 Session Progress` 是早期媒体，不能单凭它判断接通或计费。在海外用 SESTK 接听是否收费，查该笔用量记录，不从 ePDG 地址推断。
- **余额相关排障**：VOXI 的 `Payments & credit` 可查可用余额。`RP-ERROR cause=28` 不是通用的余额不足码；本例补余额后恢复发送，同时短信中心也发生了变化，无法仅凭这次前后对比隔离唯一原因。见[实测记录 004–006](05-field-records.md)及[短信排障](03-troubleshooting.md)的症状 4。

费率会调整。测试前查 [VOXI Charges](https://www.voxi.co.uk/charges)，测试后用运营商的用量或扣费明细确认每笔实际费用。
