# 建链排障：从 DNS 到 IKE

OMAPI 探测通过只说明卡侧通道可用。上线还要经过 DNS、ePDG 鉴权及 IMS 注册，按失败阶段排查。

## 症状 1：DNS 解析出 198.18.x.x（fake-ip），IKE 超时 ⭐ 高频坑

```
DNS 解析成功 (1 条): 198.18.0.102
本地出口地址      : 198.18.0.1:55331
[Step 1] IKE_SA_INIT → 198.18.0.102:500 … 超时无响应
```

`198.18.0.0/15` 是保留测试网段，常被 TUN 代理用作 **fake-IP**。上面是旧版日志：DNS 返回测试地址，本地也显示 TUN 地址，提示先排查代理。但仅凭超时无法判断运营商是否收到了包。

`2.3.0-sestk.2` 会明确标记这个范围，并在有候选真实地址时优先使用真实地址。

**解法**（任选其一，推荐 2）：

1. **临时**：关掉手机上的 TUN/VPN 代理再点「上线 VoWiFi」
2. **共存（推荐）**：代理配置里给 3GPP 域名放行直连——
   - mihomo/Clash：`fake-ip-filter` 加 `+.3gppnetwork.org`
   - 规则加：`DOMAIN-SUFFIX,3gppnetwork.org,DIRECT`
   - 注意 ePDG 域名形如 `epdg.epc.mnc<MNC>.mcc<MCC>.pub.3gppnetwork.org`，一律直连
3. 校验：重跑上线日志，`DNS 解析` 应返回运营商真实 IP（如 Vodafone UK 的公网地址），
   `本地出口地址` 应是你 Wi-Fi 网段的内网 IP

真机案例见 [05-field-records.md](05-field-records.md)。

## 症状 2：DNS 正常但 IKE_SA_INIT 仍超时

- **当前 Wi-Fi 屏蔽 UDP 500**：酒店/公司网常见。换网络（手机热点）验证
- 运营商 ePDG 屏蔽来源地区：少见；Vodafone UK 的 ePDG 全球可达（专为漫游设计）
- NAT-T 阶段才失败：UDP 4500 被挡，同样换网验证

## 症状 3：IKE 通了、EAP 阶段失败

- 分清 USIM 返回的状态字、EAP 的 `AT_MAC` 校验和最后的 IKE `AUTH` 校验。`2.3.0-sestk.2` 会终止未通过的会话，而不是带着警告继续注册 IMS。
- 确认当前活动 Profile、运营商业务开通、自动推导的 ePDG／NAI 是否匹配。保留脱敏后的失败阶段和状态码，别手动关闭校验。

## 运营商前提

- 账号须开通 VoWiFi/Wi-Fi Calling（多数海外运营商默认开）
- eSIM Profile 须含可用 USIM 密钥（EAP-AKA 在卡内完成）
- `EF_MSISDN` 为空不影响注册（号码在 IMS 鉴权中带出）

## 网络要求清单

| 项 | 要求 |
|---|---|
| DNS | 真实解析（避开 fake-ip） |
| UDP 500 | 出网放行（IKE_SA_INIT） |
| UDP 4500 | 出网放行（NAT-T/ESP-in-UDP） |
| 代理 | ePDG 流量直连，勿走 TUN 隧道 |

## 症状 4：短信 202 后收到 RP-ERROR cause=28（Unidentified subscriber）

```
>>> [发短信] ... <<< SIP/2.0 202 Accepted
❌ 运营商短信发送失败回报 (RP-ERROR, RP-MR=1, cause=28)
```

`202 Accepted` 是 SIP 层接受了请求，不保证短信中继接受或收件人收到。`RP-ERROR` 才是这次提交失败的直接证据；`RP-ACK` 也不是收件人送达回执。

按 TS 24.011，**cause 28 = `Unidentified subscriber`**（订户未在 PLMN 注册、IMSI 未被识别）；与 cause 30 `Unknown subscriber` 有别。标准没有把 28 定义成余额不足，也不能据此排除客户端配置问题。

1. **看套餐和余额**：用 VOXI 的 `Payments & credit` 核对套餐状态、可用 credit 和目的地费率。先确认充值到账，再重试；不要因通用支付报错立即重复付款。
2. **做对照测试**：在可使用相同线路的条件下，用系统短信（确认走 SMS 而非 RCS）测试同一目的地，再分别测试英国本地号码和 `+86`。仅国际方向失败时，优先查目的地限制、资费和短信中心配置。
3. **分清收与发**：能收到 MT 短信不代表可发送 MO 短信；来电可通也不证明短信已开通。

本例在 £0 时发送失败，充值到账后得到 `RP-ACK`，但成功那条也用了不同的 SMSC；这是实测关联，不是 VOXI 对 cause 28 的公开计费映射。见[实测记录 004](05-field-records.md)和[官网费率与对账](07-voxi-billing.md)。

## 症状 5：INVALID_KE_PAYLOAD (17) 重试后成功

Vodafone UK ePDG 实测**只接受 DH Group 2**（data=0002 即要求的组号）。
应用已内置自动降组重发；若手改 ePDG 或换运营商仍失败，看 `data=` 的组号对照
RFC 里 IKE DH 组定义（2=1024-bit MODP，14=2048-bit）。
