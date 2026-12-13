# SESTK VoWiFi · 2.3.0-sestk.2

## 安装与升级

- 安装包命名：`SESTK-VoWiFi-v2.3.0-sestk.2-signed.apk`。
- 本版 APK SHA-256：`2f1c7928950fa1e63a1a29c41852a6413a7fbc805626bed2224e1a2d49b9bdda`。
- Android 应用标识保持 `me.sestk.vowifi`，`versionCode` 从 7 升到 8。使用相同签名时可覆盖上一版，原有短信、通话记录和设置留在同一应用数据目录。
- 卡上已放行该签名的，不用重写 ARA-M。在「配置 → 当前 SIM / eSIM → 卡侧开通与签名指纹」可复制当前证书 SHA‑1，「配置 → 关于」可核对实际版本。
- 如果手机上原装的是 `com.furwolf.openvowifi`，那是上游包，和 SESTK 可并存；安装 SESTK 不会覆盖它或自动迁移其数据库。联调时只让一个客户端注册同一号码，避免混淆来电结果。

## 界面与使用

- 新的 SIM + Wi-Fi 图标和墨蓝／薄荷绿日夜主题，launcher、顶部应用名和常驻通知使用 **SESTK VoWiFi**。
- 顶部区分未上线、连接中和已上线；连接中可取消。首次使用指引把系统 SIM 工具箱的 ARA-M 设置与 ESTKme 管理 App 分开说明。
- 配置页集中展示读卡、诊断、版本和签名；访问日志与剪贴板时保留状态码、公开指纹等线索，省略完整卡身份与认证数据。
- 短信 `RP-ACK` 显示为「短信中心已确认」，不是收件人设备的送达回执。国际短信和电话的实际扣费仍以运营商用量明细为准，参见[费率与对账](07-voxi-billing.md)。

## 关键修复

- **ePDG 鉴权**：加密阶段丢弃明文或完整性不通过的响应，AKA 严格校验 `AT_MAC`，成功前核验服务端末轮 MSK `AUTH` 及 IMS 配置。该验证针对 EAP/AKA 会话；没有新增 X.509 证书链认证路径。
- **通话与隧道**：内层 IPv4/IPv6 分片先重组，SIP IPsec 换代为旧包保留短暂接收窗口，媒体包不再混入 SIP 日志。默认网络切换、底层失效及 IMS 注册到期可触发可取消的退避重连。
- **通话状态**：来电通知直接进入可见界面申请麦克风，按来电 ID 隔离通知动作；处理 INVITE 重传、ACK 等待和取消竞争。麦克风前台权限未就绪时不接通。
- **短信解码**：截短或编码无效的下行短信不入库，不误发 `RP-ACK`；长短信不从 UTF‑16 代理对中间拆开 emoji。

## 验收范围

本轮以 [OpenVoWiFi #1](https://github.com/GoodBoyboy666/OpenVoWiFi/issues/1) 和项目既有 VOXI 实测为线索。构建与发布版致命问题 lint 检查通过，84 个本地单元测试通过；在隔离的 Android 15 模拟器用原签名覆盖 `2.3.0-sestk.1`，验证版本、首次安装时间保留、日夜主题及卡侧授权页展示实际证书。已有运营商实测记录属于旧构建，**新版尚未在真实 eSTK/VOXI 卡上复测**。

建议用自己的卡按以下顺序验收；每项只做一次足以判断的测试：

1. **覆盖升级与认卡**：配置页确认包名、版本及原签名 SHA‑1；OMAPI 诊断显示 USIM AKA 测试命令可达（`9862` 是测试挑战被卡拒绝，不是运营商鉴权成功）。
2. **建链注册**：点「上线」，确认 ePDG 与 IMS 注册完成。遇到 fake-IP 提示时先暂停 TUN/VPN 再对照一次；遇到认证报错保留已脱敏的阶段日志，不关闭认证校验。
3. **接听和挂断**：从通知打开接听，在可见应用界面确认麦克风权限；听测双向音频，检查挂机后日志无 RTP/RTCP 乱码。
4. **恢复能力**：在线后切换一次网络并观察实际状态；看到断线提示和退避重连时可点取消。网络长久不可达时不应保持绿灯。
5. **短信**：先用已知可达的目标号码、确认资费后测试一条短消息；用日志区分 `SIP 202`、`RP-ACK` 和 `RP-ERROR`。不要为排障反复发送收费消息。

## 本地构建

```bash
./gradlew :app:testDebugUnitTest :app:assembleRelease
```

要求 JDK 21 和 Android SDK 37。构建产物为未签名 APK。先在本地环境设置 `SESTK_SIGN_STOREPASS`（必要时另设 `SESTK_SIGN_KEYPASS`），然后用上一版私钥签包：

```bash
scripts/sign-release.sh app/build/outputs/apk/release/app-release-unsigned.apk \
  /path/to/keystore key-alias app/build/outputs/sestk
unset SESTK_SIGN_STOREPASS SESTK_SIGN_KEYPASS
```

脚本用 APK 实际版本号命名，验签并核对原签名证书，再输出 SHA‑256 文件；默认使用 Android Build Tools 36.0.0，也可用 `SESTK_BUILD_TOOLS_DIR` 显式指定路径。签名密钥与口令留在个人环境中，不随仓库或安装包分发。
