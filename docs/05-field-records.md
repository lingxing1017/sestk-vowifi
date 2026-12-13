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
- 定性：应用侧 SMS over IMS 链路（RP-DATA/SMSC/202/RP-ACK 监听）全部工作正常，
  拒绝发生在**运营商业务层**——见 [03-troubleshooting.md](03-troubleshooting.md) 症状 4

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
- **来电可通证明号码在 HLR 有语音开通**——cause 28 更聚焦于短信业务本身：
  最可能是**国际短信未包含在套餐 / PAYG 无余额**，或 SMS teleservice 未开通
  （VOXI 系套餐通常「英国本地短信无限」，国际短信要余额/附加包）

### 发现的上游小毛病（仅日志层面）
- 通话中 RTP/RTCP 包（发往媒体端口 43868/43869）被通用 UDP 监听当成
  "运营商主动请求" 打成乱码日志——纯日志污染，不影响功能；
  属上游 OpenVoWiFi 的日志过滤缺失，修复思路：媒体端口流量不进 SIP 日志通道

## 记录 004（2026-12-13）：cause=28 根因坐实——VOXI credit £0

用户登录 VOXI 账户核查（截图 OCR）：

- 套餐：VOXI mobile（Vodafone UK 子品牌）
- **Payments & credit：credit £0**。页面原文："Your credit for things outside your normal plan,
  e.g. premium numbers, international calls and roaming outside of our Europe Zone"
- Content controls：Adult content blocked（默认内容过滤，与短信失败无关）

### 结论链

```
VOXI 套餐只含英国本地短信
→ 国际短信(+86)属"normal plan 之外"，须从 credit 扣费
→ credit £0
→ SMSC 在 MO-SMS 提交阶段直接拒绝 → RP-ERROR cause=28
```

与"来电可通"完全自洽：**被叫来电路由不走付费方向**，不需要 credit；
MO 国际短信是付费动作，零余额即拒。

### 已验证闭环（2026-12-13 19:5x 充值 £5 后）

- **充值流程**：VOXI 页面 Add credit £5（Mastercard），中途出过一次
  VOXI 通用报错页 "Top up error / may have been successful"，实际支付成功——
  回 Payments 页余额已变，到账短信随即送达
- **MT 短信（收）** ✅：Vodafone 到账通知完整走通
  `MESSAGE → RP-ACK 上行 → 202`，含发件人/时间/SMSC 解析
- **MO 国际短信（发 → +86）** ✅：充值前同会话内首条仍 cause=28
  （余额未到账），到账短信送达后第二条即 `202 → RP-ACK`（送达回执）
- **细节**：成功那条的 SMSC 用了 `+447785011213`——应用从**收到的短信里学到的**，
  与 EF_SMSP 里的 `+447785016005` 不同；SMSC 会话内自动切换

## 记录 005（2026-12-13）：P-CSCF 传输层漂移与主叫 403

同环境，充值后的一次完整上线。

### P-CSCF 传输层会漂移（应用已有回退，记录备查）
- 上一次会话：SIP over **TCP** 5060 直接通
- 本次会话：同一 P-CSCF 的 TCP 5060 **REGISTER 无响应** → 应用自动回退
  **UDP 5060** → 401 → 内层 IPsec SA（UDP 变体）→ 200 OK
- 结论：同一运营商的不同 P-CSCF 分配，传输层支持不一样；**TCP 失败先试 UDP**
  是必备回退，上游已实现
- 内层 ipsec-3gpp 在 UDP 变体下同样工作（`port-s=50600/spi-s` 走 UDP）

### MO 主叫国际电话 → 403 Forbidden "Credit limit reached"
- 流程：INVITE → 100 → **183+100rel/PRACK（早期媒体 RTP 放音中）** → 200(PRACK) →
  **403 Forbidden**，`Warning: 399 anonymous.invalid "Credit limit reached"`
- 早期媒体收了 530 包（≈10s）：**很可能放的就是"余额不足"的语音通告**——
  VOXI PAYG 对国际主叫做预检，余额须覆盖该目的地费率门槛
- 当时余额恰好 £5.00（短信已扣 30p 左右）；中国方向费率门槛更高
- 结论：**非应用问题**；要么继续充值抬高门槛，要么先拨英国号码
  （套餐内免费）验证 MO 语音路径
- 编码侧：本次协商 **AMR-WB 16kHz (HD), PT=97, octetAlign=true**（来话是 AMR-NB，
  出话 SDP 更高清——两端能力协商都工作）

### 其他确认项
- ePDG IKEv2 **DPD 心跳**自动应答 ✅
- IMS **定期重注册**（3590s 内 refresh）200 OK ✅
- RTP/RTCP 乱码日志污染依旧（上游小毛病，待修）

## 记录 006（2026-12-13 20:0x）：✅ 业务面 100% 闭环（收官）

继续充值后主叫 +86 **接通**；结合此前结果，四个方向全部验证完毕：

| 业务方向 | 状态 | 凭证 |
|---|---|---|
| ePDG 隧道 + EAP-AKA（卡内硬件鉴权） | ✅ | IKE_AUTH 完成、AT_MAC 校验通过 |
| IMS 注册（AKAv1-MD5 + 内层 ipsec-3gpp） | ✅ | REGISTER 200 OK（TCP 与 UDP 两种传输层都过） |
| 收短信（MT over IMS） | ✅ | Vodafone 到账短信 + RP-ACK 上行 |
| 发短信（MO → 国际 +86） | ✅ | 202 → RP-ACK 送达回执（充值后） |
| 接听来电 | ✅ | INVITE → 200 → ACK → RTP（AMR-NB） |
| 主叫拨出（→ 国际 +86） | ✅ | 183/PRACK → 200 → RTP（AMR-WB 高清） |

### 整条技术路线的最终结论

**自签 APK（不依赖任何厂商签名）+ eSTK.me 卡 STK 菜单自写 ARA-M + 安卓 OMAPI
+ 纯用户态 IKEv2/ESP + IMS**——免 root、免读卡器、免平台密钥，
VoLTE 级短信/语音全业务可用。全程唯一的"非技术"环节是运营商计费（credit 门槛）。

### 整个验证过程的踩坑清单（后来者照抄路径）

1. 下载/自建 APK → 自签（密钥固定，SHA-1 写卡一次永久）
2. eSTK.me STK 菜单 `Settings → ARA-M SHA-1` 写入哈希（选全 0 空槽）
3. 飞行模式刷一次安卓 OMAPI 规则缓存
4. 上线前关 TUN 代理或给 `+.3gppnetwork.org` 配直连（fake-ip 坑）
5. 诊断页跑一遍全绿再上线
6. 国际业务（短信/电话）先确认账户 credit 余额，零余额会被 SMSC/预检以 cause=28 / 403 拒

### 计费实测（VOXI Charges Guide v1.19 核对）

- **发国际短信（+86，属 ROW Zone 1-4）= 24p/条**——£5.00 → £4.76 的差额精确吻合
- 被拒的提交（cause=28 那几条）**不计费**
- **接听来电：免费**（ePDG 附着=网络视用户在英国本土，收电话不产生费用；未接更不涉及）
- **主叫未接通：不计费**（计费从对方应答开始；彩铃/早期媒体/403 均免费）
- 主叫已接通（→中国，Zone 1）：接通后余额未变动（24p 差额全部来自短信）——
  与费率表 "Calling from UK → Inclusive allowance" 一致，**Zone 1 通话走套餐分钟数**；
  待观察项：语音 CDR 有延迟入账可能，数小时后余额仍为 £4.76 即坐实
- 官方费率表 PDF（Charges Basic Info v1.19）：
  https://assets.ctfassets.net/49k3mgcbymb9/69rWHCyJTUFCxjbXuiOwBW/d1d35b1f8c53b75ff56486714591f887/VOXI-v5_1.19_Charges_Basic_Info_2.pdf
