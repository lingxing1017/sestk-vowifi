# 日志代号速查表（全部对过规范原文）

应用日志里每个"天书代号"的规范出处与含义。核对版本：
TS 24.011 V16.10.0（k00）、TS 31.102 V17.0.0（k00）、RFC 4187/5448/7296/3947/7383。

## 1. SIM / USIM 层

| 代号 | 含义 | 出处 |
|---|---|---|
| `6F07` | EF_IMSI | TS 31.102 |
| `6FAD` | EF_AD（MNC 长度） | TS 31.102 |
| `6F42` | EF_SMSP（短信中心） | TS 31.102 |
| `6F40` | EF_MSISDN（本机号，常空，号码在 HLR） | TS 31.102 |
| `2F00` | EF_DIR（AID 目录） | TS 31.102 |
| `A0000000871002` | USIM 应用 AID（前缀，真实 AID 以 EF_DIR 为准） | TS 31.102 |
| `A0000000871004` | ISIM 应用 AID | TS 31.102 |
| `A00000015141434C00` | ARA-M（访问规则主 applet） | GP SEAC |
| `A0000005591010…0100` | ISD-R（eUICC 管理 AID，GetEID 用） | SGP.22 |
| ATR 含 `65 73 74 6B 2E 6D 65` | ASCII "estk.me"——eSTK.me 卡的签名 | 实测 |

### AUTHENTICATE 返回（TS 31.102 §7.1.2 / §7.3.1，原文核对）

| 代号 | 含义 |
|---|---|
| 响应数据以 `DB` 开头 | **"Successful 3G authentication" 结果标签**，后跟 RES/CK/IK 长度+数据——日志里的 `(0xDB)` 就是它 |
| SW `9000` | 命令成功 |
| SW `9862` | **Authentication error, incorrect MAC**（AUTN/MAC 校验失败）——诊断用假挑战测出 9862 恰好证明鉴权引擎活着 |
| SW `9864` | Authentication error, security context not supported |
| SW `9865` | Key freshness failure |
| SW `61xx` | 还有数据待取（GET RESPONSE） |

### ARA-M 规则表解码（GET DATA ALL 输出，实测格式）

每个规则块内找 `4F <AID> C1 14 <20 字节哈希>`：

- `4F` = AID-REF-DO（放行的应用 AID），**`4F 00`（AID 空）= 放行全部 AID**——eSTK.me 四个槽全是这样，所以 USIM/ISIM 都开得了
- `C1 14 <20B>` = DeviceAppID-REF-DO，即放行的 APK 签名证书 SHA-1
- 其后 `D0/D1` 字节是 APDU/NFC 规则 DO（GP SEAC Rule-DO）
- eSTK.me 实测共 4 槽：出厂自留 `66666666…` / EasyEUICC `2A2FA878…` / **用户写入槽** / 空槽 `000…`

## 2. EAP 层（RFC 4187 §11 原文核对）

| 代号 | 含义 |
|---|---|
| code 1/2/3/4 | Request / Response / Success / Failure |
| type 23 | EAP-AKA（RFC 4187） |
| type 50 | EAP-AKA'（RFC 5448） |
| subtype 1 | **AKA-Challenge**（服务端挑战） |
| subtype 2 | AKA-Authentication-Reject |
| subtype 4 | AKA-Synchronization-Failure（SQN 失步，走 AUTS 重同步） |
| subtype 5 | AKA-Identity |
| subtype 12/13/14 | Notification / Reauthentication / Client-Error |
| RAND/AUTN | 挑战随机数 / 网络鉴权令牌 |
| RES/CK/IK | 卡算出的响应 / 加密钥 / 完整性钥 |
| MSK | 由 CK/IK 推导的会话主钥（IKE_AUTH 最终 AUTH 用） |
| AT_MAC | EAP 消息级 MAC（用 K_aut 算） |

## 3. IKE / IPsec 层

| 代号 | 含义 | 出处 |
|---|---|---|
| Notify `17 INVALID_KE_PAYLOAD` + `data=0002` | 服务端拒绝当前 DH 组、**data 字段=它要求的组号**（2=1024-bit MODP）。Vodafone UK ePDG 只收组 2 | RFC 7296 |
| Notify `16388/16389` | NAT_DETECTION_SOURCE_IP / DESTINATION_IP | RFC 3947 |
| Notify `16430` | 支持 IKE 报文分片 | RFC 7383 |
| DH 2 / 14 | 1024 / 2048-bit MODP | RFC 7296 |
| src/dst NAT 都不匹配 → 转 UDP 4500 | NAT-T 标准流程；4500 上 ESP 包前有 4 字节 non-ESP marker | RFC 3947 |
| `SK_ei/SK_ai` | IKE SA 的加密/完整性方向钥 | RFC 7296 |
| Child ESP `ESP-AES-CBC-256/HMAC-SHA256-128` | 内层业务隧道套件 | RFC 7296 |
| SPI in/out | 入/出方向 ESP 安全参数索引 | RFC 4303 |

## 4. IMS / SIP 层

| 代号 | 含义 | 出处 |
|---|---|---|
| `epdg.epc.mnc015.mcc234.pub.3gppnetwork.org` | ePDG FQDN，按 MCC/MNC 自动推导（MNC 两位补零） | TS 23.003 |
| NAI `IMSI@nai.epc.mnc…mcc….3gppnetwork.org` | ePDG 的 EAP 网络接入标识 | TS 23.003 |
| `401` + `WWW-Authenticate: Digest … AKAv1-MD5` | IMS 注册鉴权挑战（用 AKA 密钥算 Digest） | RFC 3310 |
| `Security-Server: ipsec-3gpp;…spi-c/spi-s/port-c/port-s` | P-CSCF 下发的内层 SIP IPsec 参数；客户端必须换到 server port-s + 对应 SPI 的受保护通道重发 | RFC 3329 / TS 33.203 |
| `sec-agree` | Security Agreement 协商 | RFC 3329 |
| MESSAGE `202 Accepted` | 运营商已接收短信提交（最终成败看后续 RP-ACK / RP-ERROR） | RFC 3428 |
| OPTIONS | P-CSCF 保活探测 | RFC 3261 |
| Service-Route / 注册有效期 3590s | 200 OK 下发的路由集与 TTL | RFC 3608 |

## 5. RP / SMS 层（TS 24.011 §9.4.10 原文核对）

| 代号 | 含义（规范原文翻译） |
|---|---|
| RP-MR | RP 消息参考号（重发计数用） |
| RP-DATA / RP-ACK / RP-ERROR | 提交 / 确认 / 失败回报 |
| cause 1 | 号码未分配（Unassigned number） |
| cause 8 | **运营商确定的禁止**——网络/服务商禁止该用户发 MO 短信 |
| cause 10 | 呼叫禁止类（对被叫方向的禁止） |
| cause 21 | 短消息传送被拒（设备不愿意收） |
| cause 27 | 目的地失序（Destination out of order） |
| **cause 28** | **"Unidentified subscriber"——该用户未在 PLMN 注册（IMSI 不被知晓）**。注意与 30 区分 |
| cause 30 | "Unknown subscriber"——HLR 里查无此用户（IMSI 或号码未分配给用户） |
| cause 22 | 存储满（收方向） |

> **cause 28 场景解读（本项目实测）**：SIP/IMS 层全部正常（202 已收），SMSC 在业务层拒绝。
> 结合"来电可通（HLR 有 IMS 锚点）"，Vodafone UK/VOXI 把内部失败（短信业务未开通、
> 国际短信无余额/被产品策略拒）映射成 28。规范字面只是"PLMN 里不认识这个用户"，
> 具体是哪条内部检查命中，运营商实现不公开——用排障文档症状 4 的三步测试定位。

## 6. 媒体层

| 代号 | 含义 | 出处 |
|---|---|---|
| AMR-NB 8kHz / AMR-WB 16kHz | 窄带/宽带自适应多速率编码 | RFC 4867 |
| PT=96 / DTMF=98 | RTP 载荷类型（动态协商）/ telephone-event | RFC 3551 |
| `octet-align=false` | 带宽高效模式（AMR 不按字节对齐） | RFC 4867 |
| 收包 / 乱序重排 / 丢包补帧(PLC) / 溢出追帧 | JitterBuffer 统计：PLC=丢包隐藏帧数，占比高=链路丢包多 | 实现侧 |
| 43868 / 43869 | RTP / RTCP 端口对（RTCP=RTP+1） | RFC 3550 |
