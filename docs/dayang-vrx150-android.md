# 大阳 VRX150 Android 适配记录

2026-12-04 更新。CarWithin Android `1.0.7` 收录了 `beta.4` 通过 VRX150 实车众测的适配改动。

## 实车结果

众测设备为大阳 VRX150 和 OPPO PHY110（Android 17）。仪表能显示 CarLife 画面，断开后可以重新连接，退出投屏后仪表时钟正常。手机锁屏和把 CarWithin 切到后台时，投屏继续运行。仪表上报的投屏画布为 `800×352`。

小米 13 已验证 BLE 扫码、手机热点 `0x52/0x53` 和 PXC 开流协商。

2026-12-06，小米 13（Android 16）覆盖安装校时测试包 `1.0.7 (13)` 后，VRX150 实车确认连接成功时仪表时钟保持正常。

## 目标链路

```
小米 CarWith / 百度 CarLife+
        ↓ 本机 CarLife 七通道
CarWithin Android（预览、缩放、H.264 编码）
        ↓ EasyConn / PXC
大阳 VRX150 仪表（10930 探测 + 10922/10921/10920 反向连接）
```

VRX150 使用亿连骑行投屏，和钱江赛 600、新大洲本田 NS125LA、赛科龙 RT150E 属于同一套 EasyConn/PXC 协议族。CarWithin 不修改亿连骑行 APK，也不依赖 root；它直接把 CarLife 画面按仪表协议送到车机。

## 已做的 Android 适配

- 新增输出项「大阳 VRX150（亿连）」，默认使用 `800×480` CarLife 画布和 25 FPS；实际编码尺寸仍以仪表在 `10921` 上报的宽高为准。
- 探测包名优先使用 `net.easyconn.carman.easyride`，并保留 `com.cfmoto.*`、本机包名等回退。
- 身份包回显仪表的 `supportFunction` / `supportFunctionEx`，包名对应亿连骑行时 `versionCode=37`、`appVersionFingerPrint=5.2.0`。
- 身份包回显仪表上报的 `supportFunction`；仪表带 `supportFunctionEx` 时一并回显。
- 二维码完整解析官方 `name` / `sn` / `channel` 字段；`name` 作为 Wi-Fi Direct 的设备名参与匹配，`ssid` 仍用于热点模式。
- 兼容 `action & 0x80` 的 BLE Net 配网码：这类码可能只有 `modelid/sn/action/bm`，没有 `ssid/name/pwd`。`bm` 单独保存为蓝牙地址，不作为 WLAN 直连 MAC。
- 首次连接时，CarWithin 按 `bm` 连接仪表蓝牙，发送 PhoneInfo 并等待建网通知。`status=1 / mode=8` 进入 WLAN 直连发现。`status=2` 表示仪表需要加入手机创建的热点。
- Android 10 及以上优先沿用亿连骑行的 WLAN 直连组主建网方式。手机先尝试 5 GHz，再尝试自动频段。确认本机组主地址后，通过 `0x52` 发送 SSID、密码、认证方式和组主 IPv4。
- 重连时会先等待上一次热点拆除。如果系统还留着 CarWithin 有记录的组，核对组主、SSID 和热点密码指纹后拆除，确认旧组消失才重新建组。
- 系统不支持指定 WLAN 直连组配置，或确认确实无法建立直连组时，CarWithin 在前台尝试 Android 本地热点。此时先确认独立 AP 接口，再发送 `0x52`，其中省略组主 IP 字段。已存在的其他直连组会保留，界面提示先退出该连接。
- 仪表加入热点后会通过 `0x53` 回报 `ip` 和 `mask`；CarWithin 要求地址先落在已发现 AP 的真实前缀内，`0x53` 掩码只能进一步收窄范围。PXC 探测和正式投屏都绑定该 AP 地址，不再使用 `0.0.0.0`，回连来源也必须等于已确认仪表地址。
- 重复 `0x53` 会按 IP 和掩码合并去重，新候选优先；换码、停止或取消时关闭当前探测 socket，旧批次不会阻塞下一次配网。
- BLE 配网结果与二维码、投屏会话和操作代次绑定。换码、停止 CarLife、超时或取消后，旧仪表迟到的通知不会重新建网或出画。
- PXC 收到 `0x10450` 时返回 `0x10451`，其中包含时间和时区。仪表声明 `supportSyncCorrectTime` 后才附加 `dateTime`。
- VRX150 在连接阶段按仪表请求回复 BLE 校时。`0x01` 返回手机本地毫秒值，`0x55` 返回含时区的时间字符串。配网时收到的校时请求在建网确认后处理，握手完成后保留 BLE 连接接收后续请求。
- 采集配置回包按官方 SDK 规则输出 8 或 9 字节：`supportExtendProtocol=0` 时不附加扩展字节。
- `wantEncoder=0` 时按官方 SDK 回 `1`；仪表明确给了 1/2/4 时原样回显。
- 仪表 `wantFps=0` 时，800×480 的 5 寸屏按 25 FPS 兜底，不再落到 30 FPS。
- 在 P2C 控制通道上补发 `0x000201D0 SWITCH_FRONT`：采集配置回包后一次，首帧后一次。部分亿连仪表不收这个通知就不会从等待页切到投屏页。
- 未知偶数控制命令的默认应答排除 `0x8000/0x6000` 段和官方例外命令，减少误回包。
- 启动 CarLife 时优先显式打开小米 CarWith 的 `com.miui.carlink.castfwk.usb.CarlifeAdbActivity`，其次回退 CarWith 设置页、`com.baidu.carlife.xiaomi`、独立版 `com.baidu.carlife` 和 OPPO Car+。
- 小米 CarWith 的「连接与提示」是 `ucar_wireless_switch_key` 对应的总开关，关闭时 `CarlifeAdbActivity` 不会启动 CarLife 的七个本机端口。CarWithin 等待 8 秒仍未连通时会自动打开 CarWith 设置页；用户打开开关并返回后，服务会重新建立一次完整的 60 秒拨号预算，而不是沿用已经消耗掉的旧预算。
- CarLife 回退请求和单次连接会话分离。设置页停留超过 60 秒、Activity 重建或首帧等待超时，都不会清掉待返回的请求；返回后创建新会话，旧会话迟到的 socket 回调会被丢弃。
- 仪表投屏状态跨重拨保留：用户主动停止的仪表输出不会被自动恢复；已有正式输出会在新 CarLife 会话上接回解码器，手动投屏不要求最初以“自动投屏”方式启动。

## 首次实车步骤

1. 手机安装 Android APK，授予附近设备、定位、相机和通知权限。小米系统里把 CarWithin 的省电策略设为「无限制」。
2. 仪表停在带 Wi-Fi 二维码的「手机互联 / 投屏导航」页面，确认页面上的 Wi-Fi 已开启。
3. CarWithin → 当前输出 → 大阳 VRX150（亿连）→ 扫码配对仪表。纯 BLE 配网码没有 Wi-Fi 名称时，点「蓝牙连接仪表」，保持仪表通电并靠近手机。CarWithin 会完成 GATT 建网并自动连接仪表；也可以在扫描列表里手动选择，或接管亿连骑行已经建立的 WLAN 直连。普通直连码仍会按 SSID/name 自动匹配，热点码则填写 SSID、密码和 MAC 并选择「车机热点」。
4. 回到首页点「启动本机 CarLife」。小米手机首次使用应先在 CarWith 设置中打开「连接与提示」；CarWithin 等待 8 秒未连通会自动跳转该设置页，打开开关后返回即可自动重试。百度 CarLife+ / OPPO Car+ 则按各自无线连接页面操作。
5. 手机出现 CarLife 画面后回到 CarWithin。日志里应依次出现：
   - `正在连接仪表蓝牙` 或 `仪表支持蓝牙建网`
   - `仪表要求 WLAN 直连，开始发现 P2P`，或 `手机 WLAN 直连热点已确认` / `手机热点接口已确认`
   - 手机热点路径会继续记录 `发送 0x52 手机热点参数`、`收到 0x53 车机网络` 和仪表 IP
   - `mDNS 发现 _EasyConn._tcp.` 或 `仪表接受投屏探测`
   - `仪表身份已验证`
   - `仪表协商画布：...`
   - `→ 已发 0x000201d0 SWITCH_FRONT`
   - `亿连已推送第 1 帧`
6. 仪表出画后，先在手机端操作导航；触控回传尚未实现。

如果从 `beta.3` 升级后首次连接仍提示「已有 WLAN 直连组」，可在手机的 WLAN 直连设置中断开上一版建立的组，再回到 CarWithin 重连。自 `beta.4` 起，CarWithin 在新建热点时会记录归属。

复测时记录两次的结果。先投屏并确认仪表自己的时钟，再在 CarWithin 停止投屏并断开。确认仪表回到原生界面后时钟仍正确，再用同一仪表重连一次，确认画面恢复。

## 失败时最有用的日志

在 CarWithin 输出页复制全部日志，至少保留以下片段：

- 探测目标 IP、端口、包名，以及 `0x70000011` 的返回 JSON；
- 仪表回连了哪些端口（10922/10921/10920）；
- `0x00010010` 里的 `HUID`、`supportFunction`、`sdkVersion`、`pxcVersion`；
- `10921` 上报的宽高、帧率、编码字段和 `support16`/扩展字段；
- 是否出现 `SWITCH_FRONT`、首帧长度和关键帧标记；
- 仪表实际页面（手机互联、等待投屏、黑屏、花屏）和发生时间。

这些信息足以判断是包名、身份、SWITCH_FRONT、尺寸还是编码字段不一致。

## 从亿连骑行 5.2.0 反编译确认的车型适配

工作区里的 `work/apk_decoded` 和 `work/easyride_jadx` 是完整反编译结果。和投屏主链路相关的入口如下：

- `assets/net_easyconn_machinecfg`：官方车机通道表，字段是 `id`、`code`、`is_start_up`、`is_push`、`name`。当前表里有 `KLD02`、`HYTY02`、`HYTY05`、`KY07`、`QD02`、`CL02` 等 23 个通道，没有“大阳 / VRX / DAYANG”字样，也没有可直接对应 VRX150 的本地记录。
- `assets/ec_dpi.json`：只给 `29610`、`349`、`44502` 三个通道配置了 200 DPI，VRX150 不在其中。
- `assets/virtualDisplayConfig.properties`：官方自己的虚拟显示默认是 `544×480`、`dpi=132`、`frameInterval=350`、`compressQuality=23`。这是亿连骑行 App 自己的地图/界面显示参数，不是仪表在 PXC 媒体通道里上报的尺寸；CarWithin 仍以 `10921` 的 `0x0010` 报文为准。
- `net/easyconn/carman/motofun/utils/MotorCustomMadeManager`：真正的车型定制入口。它把二维码里的 `modelid`、`carBrand`、`carModel` POST 到 `https://api.carbit.com.cn/v3.3.3/motor-custom-made.json`，返回 `customer_info`（`android_dpi`、`navi_template`、`motor_switch`、`mirror_image_switch` 等）和 `switch_list`。这些字段用于官方 App 的界面布局和功能开关，不参与 PXC 的 HUID/媒体协商。
- `net/easyconn/carman/sdk_communication/C2P/ECP_C2P_CLIENT_INFO`：身份包的真实字段和拼包顺序；CarWithin 按实车兼容策略回显 `supportFunction`，并在仪表带 Ex 时一并回显。
- `net/easyconn/carman/utils/Protocol$ReqConfigCapture` / `RlyConfigCapture`：媒体配置请求固定 32 字节，回包固定 8 字节，只有 `supportExtendProtocol != 0` 时追加第 9 字节；官方把 `wantEncoder=0` 归一为 1。

结论：VRX150 的本地车型表并不存在，官方也是靠仪表二维码里的 `modelid` 走服务端配置。CarWithin 不需要伪造亿连骑行的账号或服务端请求；真正影响投屏的是二维码连接字段和 PXC 报文。等实车日志拿到 VRX150 的 `modelid` / `channel` 后，可以在现在这版上继续加精确预设。

## 上游 Android 现状

截至 2026-12-01，CarWithin 主线的公开版本仍是 iOS 1.0.7；Android 亿连 PXC 由 PR #92 提供，安卓音频/独立 CarLife+ 由 PR #118 提供，两者都还是开放状态。另有 PR #97（凯越 625X，EYLink）和 PR #121（赛科龙 RT150E，亿连 480×720 竖屏）。本工作区是在 PR #92 基础上补 VRX150 预设和协议细节，未改动 iOS 主链路。

## 已知边界

- BLE 配网会串行等待 MTU，再订阅通知；CCCD 或写入回调缺失时按兼容模式继续，避免在鸿蒙/卓易通和部分 MIUI 版本上卡在“蓝牙服务发现超时”。
- 已并入 PR #118 的最小音频补丁：CarLife MEDIA/TTS 的 PCM 会通过 `AudioTrack` 播放，优先路由到蓝牙 A2DP/BLE、耳机或扬声器。实际路由仍取决于手机系统和当前音频设备。
- 触控/手把按键回传未实现，所有操作在手机端完成。
- 小米 CarWith 的入口和后台策略因系统版本而异；如果 CarWith 拉不起来，可安装独立版百度 CarLife+ 作为输入源。
- 鸿蒙/卓易通如果未提供 Wi-Fi Direct，WLAN 直连链路无法建立；应用会直接提示。此时需要换安卓手机，或使用支持手机热点模式的仪表。
- 发布 APK 延用适配分支的 debug 签名，可覆盖安装同签名的 beta。安装了其他签名的版本时，Android 会拒绝覆盖。

## 构建产物

- APK：`CarWithin-Android-VRX150-debug.apk`
- 版本为 `1.0.7 (13)`，标签为 `v1.0.7-android`，应用包名为 `com.xmz28.carwithin`
- APK 大小和 SHA-256 见同一版本的 `update.json`

## 版本规则

- VRX150 的预发布包使用 `1.0.7-beta.N`。实车通过出画、重连和时钟保持后，正式版本为 `1.0.7`。
- `versionCode` 用于 Android 安装和更新排序。每次发布新包时递增。

## 发布与支持

- 更新检查与 APK：`https://github.com/g95809080-cmyk/CarWithin/releases`
- 应用内入口：设置 → 关注与支持
- 微信公众号：野性生长实验室
- 小红书：952762990
- 微信赞赏码与支付宝收款码：应用内直接展示二维码
