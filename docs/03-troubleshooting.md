# 建链排障：从 DNS 到 IKE

OMAPI 全绿之后的故障都在网络侧。按日志症状对号入座。

## 症状 1：DNS 解析出 198.18.x.x（fake-ip），IKE 超时 ⭐ 高频坑

```
DNS 解析成功 (1 条): 198.18.0.102
本地出口地址      : 198.18.0.1:55331
[Step 1] IKE_SA_INIT → 198.18.0.102:500 … 超时无响应
```

**根因**：`198.18.0.0/15` 是保留基准测试网段，被 Clash/mihomo 系代理的 **fake-ip 模式**征用。
手机开着 TUN 模式代理时：

1. ePDG 域名被代理 DNS 劫持成 fake-ip（`198.18.0.102`）
2. 应用的 UDP socket 绑到了 TUN 网卡（本地出口 `198.18.0.1`）
3. IKE 包进了代理隧道——要么被节点丢弃（UDP 500 转发受限），要么出口被运营商 ePDG 拒
4. **包从头到尾没到过真实 ePDG**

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

- 检查日志 EAP-AKA 部分是否报 AT_MAC 校验问题——已知上游 v2.3.0 对服务端校验不完整
  （见上游 issue #1，安全与稳定性问题清单）
- 确认运营商侧已开通 VoWiFi（Vodafone UK/VOXI 默认可用）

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

`202` 说明 **SIP/IMS 层全部正常**（应用封装、SMSC 路由、RP-DATA 都对）。

**cause=28 的规范定义（TS 24.011 §9.4.10 原文核对）**：
"Unidentified subscriber — the subscriber is not registered in the PLMN (i.e. IMSI not known)"
（注意与 cause=30 "Unknown subscriber"=HLR 查无此用户 相区分）。
运营商把哪条内部检查失败映射成 28 不公开，但结合"来电可通（HLR 有 IMS 锚点）"，
矛头指向**短信业务开通/计费策略**，不是应用。排查顺序：

1. **先用手机系统短信发一条**（不经过本应用）：
   - 系统短信也发不出 = 与本应用完全无关，纯账号/产品问题，直接走第 3 步
   - 系统短信发得出、应用发不出 → 再回来查应用配置（SMSC/APN）
2. **换目的地**：发一条给英国本地号码。
   本地通、+86 不通 = 国际短信被套餐/风控拦（英区 PAYG 常见：VOXI 本地短信无限，
   国际短信要余额/附加包，无余额时 SMSC 直接拒）
3. **查 eSIM 产品本身**：
   - VOXI / Vodafone 官方 eSIM：短信是套餐一部分，去 My Vodafone 确认套餐在有效期、有无余额
   - **旅游数据 eSIM（挂 23415 网的第三方产品）**：多为 data-only，
     IMS 能注册、号码能下发，但 **SMS/语音在 HLR 层未开通** → cause=28 是常态，
     这不是应用问题，无解，只能换产品
4. **测收件**：从另一台手机给这个号码发一条短信。
   应用在后台监听 SIP MESSAGE——能收到 = 号码有 MT 短信业务
5. EF_MSISDN 为空 + IMS 能拿到 TEL URI 是正常组合（号码存 HLR，不存卡）

语音通话同理：data-only 产品同样会在呼叫建立阶段被拒。
（实测闭环见 [05-field-records.md](05-field-records.md) 记录 004：本组合来电语音已通
（被叫不付费所以不受 credit 影响）；短信被拒根因坐实为 **VOXI 账户 credit £0**——
VOXI 的国际短信/国际电话/付费号码/欧区外漫游全部走 plan 外 credit 计费，零余额
即被 SMSC 以 cause=28 拒绝。解法：账户里 Add credit 后重发。）

## 症状 5：INVALID_KE_PAYLOAD (17) 重试后成功

Vodafone UK ePDG 实测**只接受 DH Group 2**（data=0002 即要求的组号）。
应用已内置自动降组重发；若手改 ePDG 或换运营商仍失败，看 `data=` 的组号对照
RFC 里 IKE DH 组定义（2=1024-bit MODP，14=2048-bit）。
