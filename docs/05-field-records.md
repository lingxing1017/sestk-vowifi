# 实测记录

真实设备/卡/运营商组合的验证记录。持续追加。

## 记录 001（2026-12-13）

| 项 | 值 |
|---|---|
| 设备 | OPPO PME110（ColorOS，Android 17 / API 37） |
| 卡 | eSTK.me（ATR 历史字节含 ASCII "estk.me"） |
| Profile | Vodafone UK（23415），VOXI 系 |
| 应用 | SESTK v2.3.0-sestk.1（证书 SHA-1 `C9D8C1DF03960EA53DAAF8D25E6FDA27B4E893B5`） |

### 结果

- **OMAPI**：系统开放，双卡槽可枚举，SIM1 Session 可开 ✅
- **STK 菜单**：系统「SIM 卡应用」入口可用 ✅
- **ARA-M 写入**：卡内预置多个哈希槽位，**末两条为全 `0` 空槽**；
  选空槽写入 SESTK 证书 SHA-1 后，飞行模式刷新缓存 ✅
- **写后诊断**：
  - USIM 逻辑通道（A0000000871002）✅ 打开
  - 独立 ISIM 应用（A0000000871004）✅ 打开
  - EF_AD (6FAD) MNC 长度=2 ✅
  - EF_SMSP (6F42) SMSC `+447785016005` ✅
  - EF_MSISDN 未预置（常态）
- **结论**：**eSTK.me 卡 + 自签 APK 路线完整打通到 USIM/ISIM 通道层**；
  OMAPI 之外无任何系统阻碍

### 当时卡住的一环（已定性，非本应用问题）

上线阶段 `epdg.epc.mnc015.mcc234.pub.3gppnetwork.org` 被手机 TUN 代理
劫持为 fake-ip `198.18.0.102`，本地出口绑到 `198.18.0.1`，IKE_SA_INIT 进隧道超时。
解法见 [03-troubleshooting.md](03-troubleshooting.md) 症状 1。

### 经验沉淀

1. **ESTKme 管理 App（me.estk.lpa）没有 ARA-M 功能**——拆包确认（Flutter AOT 字符串
   + i18n 文案全量检索无 ARA 条目）。ARA-M 只在卡自己的 STK 菜单 `Settings → ARA-M SHA-1`
2. App 里也有「启动 STK 菜单」按钮，可直接跳过去，不用满桌面找「SIM 卡应用」
3. 写完 ARA-M 记得飞行模式/重启，否则安卓规则缓存还是拦

## 记录 002（2026-12-13）：ePDG + IMS 全链路打通

同记录 001 的设备/卡/Profile。关闭 TUN 代理后（真实 DNS、Wi-Fi 内网出口）：

### ePDG 建链 ✅
- ePDG `88.82.11.208:500`（`epdg.epc.mnc015.mcc234.pub.3gppnetwork.org` 真实解析 3 条）
- **DH 协商坑**：首发 DH=14 被回 `INVALID_KE_PAYLOAD (17), data=0002`，
  Vodafone UK ePDG 只收 **DH Group 2**；应用自动降组重发后通过
- NAT 检测 src/dst 均不匹配 → 转入 **UDP 4500**（NAT-T）
- 套件：IKE `AES-CBC-128/PRF-SHA1/HMAC-SHA1-96/DH2`；Child ESP `AES-CBC-256/HMAC-SHA256-128`
- **EAP-AKA 全过**：真实挑战 → OMAPI USIM 硬件 AUTHENTICATE（RES/CK/IK）→
  AT_MAC 校验通过 → EAP-Success → MSK AUTH → IKE_AUTH 完成
- ePDG 下发 IMS 内网 IPv4 + 双 P-CSCF

### IMS 注册 ✅
- P-CSCF 探测：ICMP 不通（正常，P-CSCF 常禁 ping），**TCP 5060 握手成功**
- SIP REGISTER → 401 (Digest AKAv1-MD5) → **ISIM AKA 硬件鉴权** →
  `ipsec-3gpp` 内层 SIP IPsec SA（hmac-sha-1-96 + aes-cbc）→ REGISTER **200 OK**
- 本机 TEL URI/Service-Route/注册有效期 3590s 全部拿到

### ARA-M 落卡实锤（GET DATA 原文解码）
写完哈希后 [2a] 能直接读出卡的规则表，格式 `4F <AID> C1 14 <20字节哈希>`，
**AID 为空 = 放行全部 AID**（这就是 USIM/ISIM 通道能开的原因）：

| 槽 | 哈希 | 归属 |
|---|---|---|
| 1 | `66666666 6A2BD0BA…` | estk.me 出厂自留 |
| 2 | `2A2FA878 BC7C…4AFA` | EasyEUICC 官方 |
| 3 | `C9D8C1DF 0396…93B5` | **本仓库签名（用户写入）** |
| 4 | `000…000` | 空槽（共 2 个空槽，用掉 1 个） |

### MO 短信：提交成功但被网侧拒
- SIP MESSAGE 得 `202 Accepted`，随后运营商回 **RP-ERROR cause=28（Unidentified subscriber）**
- `202` 与 `RP-ERROR` 分属 SIP 和短信中继两层；日志确认提交随后失败，未定位内部拒绝原因。见[排障症状 4](03-troubleshooting.md)。

## 记录 003（2026-12-13）：来电语音全通、MO 短信仍被拒

同 002 环境。

### 来电语音 ✅（完整通话流程实测）
- 运营商主动 `INVITE`（主叫 +86 CN Mobile），SDP 协商 **AMR-NB 8kHz, PT=96, octet-align=false**
- 回 200 OK → 收到 ACK → **通话建立**
- RTP 媒体双向流动：收包 114、丢包补帧(PLC) 61、乱序重排 0
- 挂断：发 BYE → RTP 引擎正常停止
- **结论：eSTK.me + 本应用可接听真实国际来电**，AMR-NB 编解码、JitterBuffer/PLC 全部工作
- 观察项：PLC 61/收包 114，链路丢包率偏高（跨 Wi-Fi→UK ePDG→CN 落地），
  通话可用但音质受影响；换更稳的出口会改善

### MO 短信：仍 cause=28
- 两次提交（RP-MR=1/2）均 `202 Accepted` → `RP-ERROR cause=28`
- 已能接听来电，但这不代表已开通国际发短信。后续对照了余额和实际使用的短信中心（见记录 004）。

### 发现的上游小毛病（仅日志层面）
- 通话中 RTP/RTCP 包（发往媒体端口 43868/43869）被通用 UDP 监听当成
  "运营商主动请求" 打成乱码日志——纯日志污染，不影响功能；
  属上游 OpenVoWiFi 的日志过滤缺失，修复思路：媒体端口流量不进 SIP 日志通道

## 记录 004（2026-12-13）：VOXI 显示 £0，充值到账后短信提交成功

- 用户在 VOXI 的 `Payments & credit` 页面查到可用 credit 为 **£0**；`Content controls` 是网页内容过滤，不是短信开关。
- **充值**：付款页面曾显示 `Top up error` 并提示本次付款可能已成功。之后余额更新，Vodafone 到账短信显示 **£5.00**。遇到这类通用错误，先查支付状态与余额，再决定是否重试。
- **MT 短信（收）** ✅：收到到账通知，日志为 `MESSAGE → RP-ACK 上行 → SIP 202`。
- **MO 国际短信（发 → +86）** ✅：到账通知前收到 `RP-ERROR cause=28`；到账通知后重试收到 `SIP 202 → RP-ACK`，确认短信中继接受。
- 成功那条短信使用从下行通知中取得的 SMSC，与最初从 `EF_SMSP` 读取的不同。余额和 SMSC 两个变量都变了，不能把这次成功归因于唯一变量，也不能把 cause 28 当成余额错误码。

## 记录 005（2026-12-13）：P-CSCF 传输层漂移与主叫 403

同一环境的一次完整上线，日志包含充值通知前后的事件。

### P-CSCF 传输层会漂移（应用已有回退，记录备查）
- 上一次会话：SIP over **TCP** 5060 直接通
- 本次会话：新分配的 P-CSCF 在 TCP 5060 上 **REGISTER 无响应** → 应用自动回退
  **UDP 5060** → 401 → 内层 IPsec SA（UDP 变体）→ 200 OK
- 结论：同一运营商的不同 P-CSCF 分配，传输层支持不一样；**TCP 失败先试 UDP**
  是必备回退，上游已实现
- 内层 ipsec-3gpp 在 UDP 变体下同样工作（`port-s=50600/spi-s` 走 UDP）

### MO 主叫国际电话 → 403 Forbidden "Credit limit reached"
- 流程：INVITE → 100 → **183+100rel/PRACK（早期媒体 RTP 放音中）** → 200(PRACK) →
  **403 Forbidden**，`Warning: 399 anonymous.invalid "Credit limit reached"`
- `200 OK` 是对 **PRACK** 的回应，不是对 **INVITE** 的接通回应。AMR-WB 16 kHz RTP 是这次未接通尝试的早期媒体；未核实语音内容。
- 运营商在 Warning 文本中明确提示 credit 限制。没有这次呼叫的逐笔扣费记录或所需余额门槛；先查可用余额与套餐，不从日志推算需要充多少钱。

### 其他确认项
- ePDG IKEv2 **DPD 心跳**自动应答 ✅
- IMS **定期重注册**（3590s 内 refresh）200 OK ✅
- RTP/RTCP 乱码日志污染依旧（上游小毛病，待修）

## 记录 006（2026-12-13 20:0x）：✅ 业务面 100% 闭环（收官）

充值到账后，用户确认短信发送、呼出和接听均成功；结合此前的来信日志，本次组合的四个业务方向都验证了。

| 业务方向 | 状态 | 凭证 |
|---|---|---|
| ePDG 隧道 + EAP-AKA（卡内硬件鉴权） | ✅ | IKE_AUTH 完成、AT_MAC 校验通过 |
| IMS 注册（AKAv1-MD5 + 内层 ipsec-3gpp） | ✅ | REGISTER 200 OK（TCP 与 UDP 两种传输层都过） |
| 收短信（MT over IMS） | ✅ | Vodafone 到账短信 + RP-ACK 上行 |
| 发短信（MO → 国际 +86） | ✅ | 充值后 `SIP 202 → RP-ACK`，短信中继接受 |
| 接听来电 | ✅ | INVITE → 200 → ACK → RTP（AMR-NB） |
| 主叫拨出（→ 国际 +86） | ✅ | 用户确认充值后已接通；记录 005 的 `183/PRACK` 是此前未接通的尝试 |

### 整条技术路线的最终结论

**自签 APK（不依赖任何厂商签名）+ eSTK.me 卡 STK 菜单自写 ARA-M + 安卓 OMAPI
+ 纯用户态 IKEv2/ESP + IMS**——免 root、免读卡器、免平台密钥，
本次实测组合上收发短信、接打电话可用。是否收费另查运营商用量明细。

### 整个验证过程的踩坑清单（后来者照抄路径）

1. 下载/自建 APK → 自签（密钥固定，SHA-1 写卡一次永久）
2. eSTK.me STK 菜单 `Settings → ARA-M SHA-1` 写入哈希（选全 0 空槽）
3. 飞行模式刷一次安卓 OMAPI 规则缓存
4. 上线前关 TUN 代理或给 `+.3gppnetwork.org` 配直连（fake-ip 坑）
5. 诊断页跑一遍全绿再上线
6. 国际短信和电话测试前，先核对套餐、目的地标价和可用 credit，避免拿错误码猜扣费。

### 计费观察与官网交叉核验

- 充值通知显示 **£5.00**；发出一条 `+86` 短信并获得 `RP-ACK` 后，查看余额为 **£4.76**。差额 **24p** 与官网 `Texting from UK → ROW 1–4` 价格一致，但不是逐笔账单。
- 实际点击官网表格确认：**`Calling from UK → Zone 1` 为 1p/分钟**，并非 `Inclusive allowance`。单凭余额快照，看不出那通电话是否已扣款；海外接听也不能从 UK ePDG 推断为免费。
- 公开截图、完整标价和查询路径见 [07-voxi-billing.md](07-voxi-billing.md)。
