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
