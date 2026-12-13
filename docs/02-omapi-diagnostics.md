# 诊断输出逐字段解读

应用「配置 → SIM / OMAPI 诊断」的输出怎么读。以一次真机输出为例拆解。

## 设备段

```
设备型号 : OPPO PME110
系统版本 : Android 17 (API 37)
应用包名 : me.sestk.vowifi
当前App签名 SHA-1   : C9D8C1DF…
```

- 包名与 ARA-M 无关（校验只看证书 SHA-1），新旧包名可并存
- 签名 SHA-1 必须与卡内 ARA-M 写入的一致

## [测试 1] Carrier Privileges & Telephony

```
simState        : 5 (5=READY)          ← 卡就绪
simOperator     : 23415 (Vodafone)     ← 当前启用的 Profile 运营商
hasCarrierPrivileges() : false         ← 正常，不影响 OMAPI（那是 ARA-C 运营商特权，另一套）
getIccAuthentication(...): SecurityException ← 正常，普通应用无 MODIFY_PHONE_STATE 权限
```

`hasCarrierPrivileges() == false` 不是问题——OMAPI 走的是 ARA-M，不是 ARA-C。

## [测试 2] OMAPI 探测

```
发现 OMAPI Reader 数量: 2                     ← 系统开放了 OMAPI，ROM 没阉割
Reader: SIM1 | 在位=true
Session 打开成功, ATR = 3B9F…65 73 74 6B 2E 6D 65 …   ← ATR 历史字节 ASCII "estk.me"，卡身份确认
```

**认卡小技巧**：ATR 中段 `65 73 74 6B 2E 6D 65` = "estk.me"。

### 通道探测三连

```
[2a] ARA-M (A00000015141434C00) …
[2b] ISD-R (A0000005591010…)     …
[2c] USIM/ISIM 通道 (A0000000871002 / 04) …
```

- 全部 `SecurityException: no APDU access allowed` → **签名哈希未命中 ARA-M**（去写卡，见 01 文档）
- [2a]/[2b] 通了但 [2c] 拦 → 卡给第三方哈希的规则范围不含 USIM/ISIM AID（个别卡固件如此）
- [2c] 通了 → 后台自动跑无害 AKA 测试指令，结果直接决定 VoWiFi 可行性

## 上线日志（前台服务）

```
✅ OMAPI 已连接 SIM1 并打开 USIM 逻辑通道        ← ARA-M 已命中，鉴权通道就绪
✅ 检测到独立 ISIM 应用，已打开 ISIM 逻辑通道
✅ EF_AD (6FAD) MNC 长度=2                      ← 读卡正常
✅ EF_SMSP (6F42) SMSC: +447785016005           ← 短信中心，Vodafone UK
ℹ️ EF_MSISDN (6F40) 未预置本机号码              ← 常态，不影响 IMS 注册（号码走 IMS 鉴权注册）
目标 ePDG 域名/IP : epdg.epc.mnc015.mcc234.pub.3gppnetwork.org   ← 按 MCC/MNC 自动推导
初始 NAI (IDi)    : 023415******728@nai.epc.mnc015.mcc234.3gppnetwork.org  ← IMSI@NAI，格式正确
DNS 解析成功 (1 条): 198.18.0.102               ← ⚠️ fake-ip！见 03 排障文档
本地出口地址      : 198.18.0.1:55331            ← ⚠️ TUN 网卡地址，同上
[Step 1] IKE_SA_INIT → …:500 … 超时             ← 包进了代理隧道，从未到达真实 ePDG
```

前五行全绿即代表「卡 + 手机 + 签名」三环全部打通；
从 `DNS 解析` 开始的问题属于网络环境，见 [03-troubleshooting.md](03-troubleshooting.md)。
