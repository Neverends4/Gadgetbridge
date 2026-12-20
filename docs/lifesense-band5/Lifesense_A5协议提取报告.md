# Lifesense A5 协议提取报告（来自官方 APK 4.10.1）

## 来源

- `S:\Transfer\Lifesense_4.10.1.apk`（62 MB，用户放置）
- `S:\Transfer\gatt_hash_E6CC975607026C8A06EA34AB1E793D70`（1410 B，两份内容相同）
- 反编译：`jadx 1.5.7 --no-res`，输出在 VM `~/lifesense_src`，BLE 相关子集已复制到 `lifesense_src/ble/`

## 1. gatt_hash 文件是什么

它是 **Android BLE GATT 缓存**，不是 HCI 抓包。解析出的 UUID 序列确认：

| Service UUID | Handle |
|---|---|
| `00001800` GAP | 0x1 |
| `00001801` | 0xa |
| `0000180a` Device Info | 0xb |
| `0000a500` Lifesense A5 | 0x1a |
| `0000a700` Apollo/DFU | 0x23 |
| `0000fcc0` ANCS | 0x2b |
| `00003802` | 0x33 |
| `0000180d` Heart Rate | 0x37 |

A5 关键特征（官方源码 `IDeviceServiceProfiles.java` 明确定义）：

- `0000a501` — **A501**，Indicate/Notify，手环 → 手机
- `0000a502` — **A502**，Write，手机 → 手环

这和之前从蓝牙日志里看到的 handle `0x22` / `A502` 完全吻合，也证明之前截图里的“FEE0”是我误读，实际是 `A500`。

## 2. 帧格式（`A5ProtocolParser.encodePackage`）

**重要修订（2026-11-25 13:25）：`FE01` 不是 A5 帧头，而是 protobuf 流的头。**

A5 帧布局：

```
<packetSerial:2> <totalLength:1> <frameSeq:1> <command/data...> <crc32:4>
```

- `packetSerial` 第 1 字节 bit7 必须为 1；官方默认推送序列为 `8000`
- `totalLength` = 4（帧头）+ 内容长度 + 4（CRC），即 `内容长度 + 8`
- `frameSeq` 从 `01` 开始；分包时后续帧以单字节帧序号开头，不再带包序号
- 分包数：`ceil((totalLength - 16) / 19) + 1`（`totalLength <= 16` 时为 1 包）
- CRC32：多项式 `0xEDB88320`，**初值 0，无最终异或**，对命令/内容字节计算
- `FE01` 出现在 `ProtobufManager.formatData()` 里，是 A501 推送的 protobuf 数据包头

## 3. 认证握手（`ProtocolCommand.getAuthResponseCommand`）

手环连接后从 A501 发 login request。手机回：

```
01 + unix_timestamp(4 bytes BE) + timezone_code(1 byte) + 02
```

- **首次 login 响应**（`currentCmdVersion == null`）使用 UTC 偏移小时数，中国 UTC+8 是 `08`，不是 `50`
- `0x50` 是 `getTimezoneCode()` 的 15 分钟编码，只在已拿到 `commandVersion` 的后续流程使用
- 帧封装：沿用 login request 的 `packetSerial`，`length = authCommand.length + 4`，`frameSeq = 01`，CRC 只对 authCommand 计算
- 之后手环才会通过 A501 推送 protobuf 数据

公开文章里看到的 `80 01 0b 01 01 5a641542 0a02 xxxxxxxx` 就是同类命令，其中 `0b` 是长度、`01 01` 是命令/子命令。

## 4. 关键命令码（`PacketProfile`，已解析 jadx 替换常量）

| 命令 | 数值 | 含义 |
|---|---|---|
| `PACKET_RESPONSE_COMMAND` | 0x01 | 通用应答 |
| `PEDOMETER_DEVIE_INFO` | 0x50 (80) | 用户信息/设备信息 |
| `DAILY_MEASUREMENT_DATA` | 0x51 (81) | 当日测量数据 |
| `SLEEP_DATA` | 0x52 (82) | 睡眠数据 |
| `HEART_RATE_DATA` | 0x53 (83) | 心率数据 |
| `QUERY_DEVICE_CONFIG_INFO` | 0x66 (102) | 查询配置 |
| `PUSH_USER_INFO_TO_PEDOMETER` | 0x68 (104) | 推送用户信息 |
| `PUSH_ALARM_CLOCK_TO_PEDOMETER` | 0x69 (105) | 闹钟 |
| `PUSH_HEART_RATE_DETECTION_PEDOMETER` | 0x6D (109) | 心率检测 |
| `PEDOMETER_DATA_80` | 0x80 (128) | 计步数据同步 |
| `PEDOMETER_DATA_82` | 0x82 (130) | 数据 |
| `PEDOMETER_DATA_83` | 0x83 (131) | 数据 |
| `PEDOMETER_DATA_8B` | 0x8B (139) | 数据 |
| `PEDOMETER_DATA_8C` | 0x8C (140) | 数据 |
| `PEDOMETER_DATA_C7` | 0xC7 (199) | 数据 |
| `PEDOMETER_DATA_C9/CA/CE` | 0xC9/0xCA/0xCE | 数据 |

A5 的历史数据主要通过 **A501 主动推送 `FE01` 封装的 protobuf**（`onNewDeviceMeasureDataNotify`）完成；A6 设备则用 `ReqestComand(30/34)` 主动请求运动/睡眠。

## 5. 已实现的 Gadgetbridge 改动（本轮）

- 新增 `devices/lifesense/LSBand5Constants.java`
- 新增 `service/devices/lifesense/LSBand5Support.java`
  - 注册 `A500` + `0x180A`
  - 打开 A501 通知
  - 以 `WARN` 级别记录所有 A501 通知，日志关键字统一为 `LSBAND5`
  - 识别 A5 帧（首字节 bit7）与 FE01 protobuf 流，支持多帧重组
  - 识别 login request，生成正确认证响应并写到 A502
  - 实现 Lifesense CRC32 与正确的 A5 帧封装
- `LSBand5Coordinator` 改为使用 `LSBand5Support`
- APK：`Gadgetbridge-LSBand5-A5-v2026.11.3-259-debug.apk`（已编译成功）

## 6. 尚未完成

- protobuf 步数/睡眠/心率 payload 的实际解析（官方 APK 里有 `LSHSportRec`、`ProtobufManager`、`ByteDataParser` 等完整定义，可继续移植）
- 帧重组与多包场景的实机验证
- 心率服务 `0x180D` 的实时值写入 SampleProvider

## 7. 关于新 root 安卓机

新设备 `5929ac517d43` 短暂出现后也从 ADB 掉线；而且 `/data/misc/bluetooth/logs` 仍无 shell 读权限。既然已经从 APK 拿到协议，不再依赖 HCI snoop。若后续仍需抓包，请在 crDroid 开发者选项里设置 Root 访问为“仅 ADB”，再开关一次蓝牙。

## 8. 为什么上一版看不到 `A501 notify:` / `A5 frame`

1. **设备条目可能仍是 H59/unknown**  
   新版本只是新增了 `LS_BAND_5` 设备类型；旧的 H59 配对条目不会自动迁移。需要在 Gadgetbridge 里删除旧的 H59 设备条目，重新扫描并选择 **LS BAND 5 (Lifesense, experimental)**。只有这样才能加载 `LSBand5Support`。

2. **日志文件名不对**  
   Gadgetbridge 的文件日志不是 logcat 实时面板，而是在：
   ```
   /sdcard/Android/data/nodomain.freeyourgadget.gadgetbridge/files/gadgetbridge.log
   ```
   需要在“调试 → 写日志文件”打开后，重新连接一次，再打开该文件，搜索 `LSBAND5`。

3. **上一版封包格式错误**  
   上一版把 `FE01` 当 A5 帧头，并错误地用 `0x50` 做首次时区码；新版已改为 `packetSerial + length + frameSeq + command + crc32`，首次时区码改为 `08`。

4. **新版增加了启动日志**  
   连接后如果 `LSBand5Support` 真的加载，日志里一定会出现：
   ```
   LSBAND5 support constructed
   LSBAND5 initializeDevice start
   LSBAND5 characteristics: A501=true A502=true
   ```
   若完全没有这些行，就是设备类型没选对；若有这些行但没有 notify，则需要检查 A501 CCCD 是否写入成功。

## 9. 日志开关失败修复（2026-12-09）

- 现象：调试页打开「Write log files」提示失败，点「Initialize logging / Restart logging」没反应。
- 原因：旧代码强制用 `FileUtils.getExternalFilesDir()`，该目录不可写时直接抛异常；而 Restart 按钮在 checkbox 未勾选时会传 `false`，只是停止日志。
- 修复：
  - `Logging.createLogDirectory()` 外部目录不可写时自动回退到应用内部目录：
    ```
    /data/user/0/nodomain.freeyourgadget.gadgetbridge/files/logs/gadgetbridge.log
    ```
  - 去掉设置页和调试页的前置外部目录检查，直接交给 `Logging` 处理。
  - Restart 按钮强制 `setFileLoggingEnabled(true)` 并勾选开关。
  - 开启后开关的摘要会显示实际日志路径。
- 通过 Debug → **Share log** 可以把内部目录的日志通过 FileProvider 分享出来。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.4-260-debug.apk`（`versionCode=260`）。

## 10. 实机日志分析（2026-12-09 19:59–20:01）

用户从 `\\192.168.66.66\Storage\Transfer\gadgetbridge.log` 提供日志，结论：

- `LS_BAND_5` 设备类型已正确识别（日志 512 行）。
- `LSBand5Support` 已加载（576 行 `support constructed`）。
- A501/A502 均找到，A501 通知已开启（630–631 行）。
- 固件/硬件版本已读到：`hw=H1004 fw=T211`。
- 手环确实发出了 login request：
  ```
  80011601AA01FEFEDD655014A47D72FE9BFF5CD7
  02FD3393C40F7000000000000000000000000000
  ```
- 解析验证：
  - `packetSerial=8001`
  - `totalLength=0x16=22`
  - 官方分包数 `ceil((22-16)/19)+1 = 2`
  - 第一包数据 16 字节，第二包数据 19 字节，拼接后取前 18 字节为内容，后 4 字节为 CRC：
    ```
    content = AA01FEFEDD655014A47D72FE9BFF5CD7FD33
    crc     = 93C40F70
    ```
  - 用 Lifesense CRC32 复算得到 `93C40F70`，**完全一致**，说明协议解析方向正确。
- 卡住原因：`LSBand5Support.calculateFrameCount()` 用了整数除法：
  ```
  ((22 - 16) / 19) + 1 = 1
  ```
  而官方用 `Math.ceil`，正确值应为 2。于是第一包被误判为完整包且数据不足，代码提前重置状态，第二包 `02...` 被当成“未知 A501 payload”。认证响应从未发出。
- 修复：改为 `(int) Math.ceil((totalLength - 16) / 19.0) + 1`；数据不足时不再重置状态，继续等待后续帧。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.5-261-debug.apk`（`versionCode=261`）。

## 11. 第二份日志：分包数已修正，但第二帧未出现（20:12）

- 用户再次提供日志，确认分包数修复生效：
  ```
  LSBAND5 A5 frame serial=8001 len=22 seq=1/2 raw=80011601AA01FEFEDD655014A47D72FE9BFF5CD7
  ```
- 但日志里没有出现第二帧 `02...`，因此仍没有发出认证响应。可能是日志复制太早，也可能是该固件在等手机先回应。
- 认证响应只需要 `packetSerial`，不需要完整 login payload。新版改为：在 A501 收到第一帧（`seq=1`）且尚未认证时，立即发送 auth response；第二帧若到达仍会记录，但不会重复认证。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.6-262-debug.apk`（`versionCode=262`）。

## 12. 第三份日志：认证帧被手环拒绝（20:19–20:20）

- 日志确认 auth response 已写出：
  ```
  LSBAND5 sending auth response: 80010B01016B19474E0802F3A42AB4
  ```
  CRC 与时间戳复算均正确，但手环每 7 秒重发 login request，约 21 秒后主动断开（`GATT_CONN_TERMINATE_PEER_USER`），Gadgetbridge 随即进入自动重连，所以 UI 显示 waiting reconnect。
- 根因：官方 `PedometerWorker.onCharacteristicChange()` 对 A5 服务**硬编码** `decodePackage(uuid2, bArr, "AA01")`，即 expected commandVersion 是 `AA01`。login 帧第 4–5 字节正是 `AA01`。
  - 因此 `getAuthResponseCommand("01", "AA01")` 走 `str2.length()>2` 分支，时区码应为 `getTimezoneCode()` 的 `50`，不是 `08`。
  - `encodePackage(serial, command, "AA01")` 会在帧中插入 `AA01`，并对 `AA01 + command` 计算 CRC32。
- 旧认证帧 `80010B0101…0802…`（无 AA01、时区 08）被手环拒绝；正确形式应为：
  ```
  80010D01 AA01 01<timestamp>5002 <crc32(AA01+command)>
  ```
- 已修复：`LSBand5Support` 检测 `AA01` commandVersion，认证命令时区改为 `50`，帧封装带上 `AA01`，CRC 覆盖 `AA01+command`；packet complete 日志也会剥离 AA01 后显示真正的 payload 命令（本次为 `FE`）。
- `device does not support sync` 提示是预期的：当前还没有实现 ActivitySampleProvider/同步按钮；认证通过后数据由 A501 主动推送，后续再落库。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.7-263-debug.apk`（`versionCode=263`）。

## 13. 第四份日志：真正的根因——认证帧被 CheckInitializedAction 取消（20:28）

这份日志同时包含 261/262/263 三个版本的记录，263 版发出的认证帧格式已经完全正确：

```
LSBAND5 sending auth response: 80010D01AA01016B1949695002E13BD252
```

逐项复算确认全部正确：
- 帧结构 `8001 0D 01 AA01 01 6B194969 50 02 E13BD252`
- CRC32(`AA01016B1949695002`) = `E13BD252` ✓（与官方 0xEDB88320/init 0/no-final-xor 一致）
- 时区码 `50` = `getTimezoneCode("GMT+08:00")` = `((8*60+0)/15)+48 = 0x50` ✓
- login request 的 CRC `93C40F70` = CRC32(包含 AA01 的 content) ✓

**真正的根因**（日志第 5412–5417 行）：

```
Aborting device initialization, because already initialized
exec: #1 CheckInitializedAction abort=true
exec: #1 returned false, cancelling further actions in transaction
```

- login request 是在 `initializeDevice()` 事务执行到 #9 `NotifyAction(A501)` 时，由 `onDescriptorWrite` 回调同步触发的 A501 notify。
- 此时设备状态仍是 **INITIALIZING**（#10 `SetDeviceStateAction INITIALIZED` 还没执行）。
- `sendAuthResponse()` 调用 `performInitialized()`，看到 `isInitialized()==false`，于是先入队一个 `CheckInitializedAction` + `initializeDevice()`。
- 等这个事务真正执行时，前一个 initializeDevice 事务已经把设备设为 INITIALIZED，`CheckInitializedAction` 判定"已初始化"返回 false，**整个事务被取消，认证 write 从未下达 A502**。
- 结果：手环收不到认证，每 7 秒重发一次 login，约 21 秒后 `GATT_CONN_TERMINATE_PEER_USER` 主动断开，Gadgetbridge 自动重连 → UI 显示 waiting reconnect。

**修复**：`sendAuthResponse()` 不再用 `performInitialized()`，改为

```java
TransactionBuilder builder = createTransactionBuilder("LSBAND5 A5 auth response");
builder.write(a502, frame);
builder.queue();
```

参考同源码树 `Beyond3ProSupport.handleIncomingFrame()` 在 notify 回调里直接回复的标准写法。设备已经连上并初始化，无需再检查/初始化。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.8-264-debug.apk`（`versionCode=264`）。

**验证要点**：新日志里认证帧后应出现

```
LSBAND5 auth response queued to A502
exec: #1 ... WriteAction 0000a502 ... enable
```

且不再出现 `CheckInitializedAction abort=true`。若手环接受认证，login 重发会停止，随后出现 `LSBAND5 protobuf chunk: FE01...`。

## 14. 认证成功确认与 A503 修复（20:43 日志）

264 版日志证实认证帧已真正写入并**被手环接受**：

```
exec: #1 WriteAction 0000a502 >@ 80010D01AA01016B194BAB5002D91958F7
```

- 20:38 连接：认证写入后手环不再重发 login，连接保持约 2 分半，直到用户 20:40:41 手动断开（之前是 21 秒必被踢）。
- 20:40 重连与 20:43 重新配对后：login → auth response 流程同样正常。
- `CheckInitializedAction abort` 不再出现，`waiting reconnect` 消失。

**剩余问题**：认证成功后手环保持 connected 但不推送数据。

官方代码排查结论：

1. `ProtocolStackClassifier.getDataSyncProtocolStackA5()`：A5 同步流程 = `CONNECT_DEVICE → READ_DEVICE_INFO → SET_INDICATE_FOR_CHARACTERISTICS → WRITE_AUTH_RESPONSE → WAITING_TO_RECEIVE_DATA`，**认证后官方什么都不发**，纯等手环主动推送。所以"手环不推数据"不是缺命令。
2. 官方 `BluetoothGattHandler` 对 A5 服务启用的特征列表是 `["A501","A502","A503"]`，`PedometerPairWorker` case 10 也显式开启 A501+A503。**我们此前只开了 A501 的 indicate，漏了 A503 notify**——如果手环经 A503 推数据就会完全丢失。

已修复：`initializeDevice()` 同时对 A501（indicate）和 A503（notify）开启通知；`onCharacteristicChanged()` 同时接收两个特征的数据。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.9-265-debug.apk`（`versionCode=265`）。
- 验证要点：新日志应出现 `LSBAND5 enabled A503 notifications`；连接后若手环推数据，A501/A503 上会出现 protobuf 帧（`FE01` 头）或其他 A5 帧。

## 15. 0x50 设备信息包与用户信息响应（265 版日志 20:57）

开启 A503 后，手环立刻开始发真正的业务包：

```
A503 notify: 80032001AA0150E4017059B31F343331423254323131483130305001000000005D8CF423000000
packet complete serial=8003 cmd=50 payload=50 E4017059B31F "431B2T21H100P" 01 00000000
```

- 命令 `0x50` = `PacketProfile.PEDOMETER_DEVIE_INFO(80)`（确认信息命令）
- payload 含手环 MAC（E4:01:70:59:B3:1F）与型号串 ASCII `431B2T21H100P`
- 手环**每 4 秒重发**，约 13 秒后 `GATT_CONN_TERMINATE_PEER_USER` 主动断开 → 265 版"时不时 reconnecting"的原因。与 login 模式相同：等响应，超时踢线。

官方处理（`PedometerWorker.analyzeDataPacket()`）：

- 收到 `0x50` → 回 **28 字节用户信息**（`getPedometerUserInfoByte`）：
  `[0]=0x50, [1..4]=unix ts, [5..8]=体重70.0f(0x428C0000 BE), [9..12]=身高1.75f(0x3FC00000 BE), [13]=STEP(1), [14..17]=周目标100000(0x000186A0 BE), [18..21]=0, [22]=0, [23]=心率检测开启(1), [24..27]=禁用窗口08:00-22:00`，用 `encodePackage(serial, userInfo, AA01)` 写 A502。
- 其他命令 → 普通 ACK `getNormalResponsePackage("01", cmd)` = `cmd + 0x01`。
- login（FE）不在 analyzeDataPacket 范围内，不回 ACK。

已实现：`respondToPacket()` 按命令分发，`buildUserInfoCommand()` 按官方默认用户（70kg/1.75m/10万步目标）构造 28 字节记录。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.10-266-debug.apk`（`versionCode=266`）。
- 验证要点：0x50 收到后应出现 `sending user info response: 80012B01AA01 50...`（len=0x2B=28+4+2? 实际=AA01+28字节=30字节+4=0x22…注意 30+4=34=0x22 会分 2 帧发出）。手环停止重发 0x50 且连接保持即成功，随后可能推 `PEDOMETER_DATA_80` 等测量数据。

## 16. 用户信息响应被 MTU 截断 → 官方分帧实现（266 版日志 21:07）

266 版用户信息响应已发出，但手环继续重发 0x50，13 秒踢线：

```
sending user info response: 80032201AA01506B195274428C...91801F7B   (38 字节单帧)
exec: WriteAction >@ 80032201AA01506B195274428C00003FC0000001        (只有 21 字节!)
```

根因：**38 字节超过 BLE 默认 MTU 有效载荷（23-3=20 字节）**，write 被 Android 截断，手环收到残缺帧 CRC 不过 → 继续重发 0x50 → 超时断开。

官方 `encodePackage` 本来就严格分帧：
- `data = body(含AA01) + crc32`，`totalLength = data.length`
- 帧数 = `totalLength<=16 ? 1 : ceil((totalLength-16)/19)+1`
- 帧1 = `serial(2) + totalLength(1) + seq(1) + data[0:16]`（共 20 字节）
- 帧2..n = `seq(1) + data[每帧19字节]`

对 34 字节 data（AA01+28字节用户信息+CRC）：帧1 20 字节 + 帧2 19 字节，均在 20 字节限制内。我们此前把整个包塞进单帧，正是被截断的原因。

已实现 `encodeA5Frames()` 按官方逻辑分帧，认证响应/用户信息/普通 ACK 统一走此函数，同一事务内顺序写入。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.11-267-debug.apk`（`versionCode=267`）。
- 验证要点：0x50 后应看到两条 `sending ...: frame (multi)` 日志（20 字节 + 19 字节帧）；手环停止重发 0x50、连接稳定即为成功，随后应推送 PEDOMETER_DATA_80 等测量数据。

## 17. 数据洪流打通与落库实现（267/268 版）

267 版分帧修复后**握手全部打通**：用户信息响应被手环接受，手环立刻开始批量推送历史测量数据：

- `cmd=0x51`（DAILY_MEASUREMENT_DATA 日汇总）：serial 8005/8006
- `cmd=0x57`（PER_HOUR_MEASUREMENT_DATA 每小时测量）：serial 8191+ 连续推送

**数据格式**（PatternBuilder `pedometerMeasurementPerTime`，每条 19 字节，实测验证）：

```
steps(3B BE) utc(4B BE unix秒) exAmount(2B sfloat) calories(4B float)
exerciseTime(2B BE, 分) distance(2B BE, 米) status(1B) batteryVoltage(1B, v=b/100+1.6)
```

- sfloat：首 nibble 为指数（>7 减 16），余 3 hex 位为尾数
- float：首字节（有符号）为指数，余 3 字节为尾数
- status：bit7-5 运动强度、bit4-3 睡眠状态、bit2-0 电量格数
- 实测：cmd=57 相邻 utc 差 3600 秒（小时），cmd=51 差 86400 秒（天）；电压 EA→3.94V 合理

**落库实现（268 版）**：

- GBDaoGenerator 新增 `LSBand5ActivitySample` 表（steps/distanceCm/activeCalories/rawKind/HR + 通用属性）
- `LSBand5SampleProvider extends AbstractSampleProvider`
- Coordinator：`supportsActivityTracking=true` + `getSampleProvider`
- Support：0x57 记录 → 样本落库（距离米→cm×100，卡路里 kcal→cal×1000，rawIntensity=steps）；0x51 日汇总只 ACK 不落库（避免与小时数据重复计数）；带历史去重（每次连接手环重推全部历史）
- 编译过程中修了两个错误：DaoSession 的 import 是 `nodomain.freeyourgadget.gadgetbridge.entities.DaoSession`；`addGBActivitySamples` 接收 `List<T>`

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.12-268-debug.apk`（`versionCode=268`）。
- 验证要点：连接后日志出现 `LSBAND5 measurement utc=... steps=...` 与 `stored N new activity samples`；App 活动图表/步数出现历史数据。

## 18. deviceId 变化问题与实时差分落库（268→269 版）

**268 版重要验证成功**：22:00 整点手环推送 0x57 归档记录，解析 `steps=5582 kcal=139.2 dist=4220m` 与手环屏显（5445步/134.4大卡）吻合，`stored 1 new activity samples` 落库成功。同时确认 0x51 是**每 20 秒实时推送的当天累计值**（5459→5622→5637→…递增）。

**"数据全 0"的两个原因**：

1. 删除设备重新配对会创建新 Device 记录（新 deviceId），已存样本挂在旧 deviceId 下，图表查询不到 → 样本丢失。**尽量少删设备**。
2. 复核发现 0x57 的值也是**当天累计**而非小时增量（与 0x51 累计、手环屏显三方一致），268 版直接落库会造成图表爆表——改为仅 ACK。

**269 版改动**：

- 0x51 实时推送 → 差分为增量后落库（首包建立基线；负差分视为跨天/手环重置并重新基线；零增量跳过；初始化时清基线）
- 0x57 → 仅 ACK（避免与 0x51 增量重复计数）
- 实时基线日志：`LSBAND5 realtime baseline set` / `realtime activity utc=... totalSteps=...`

**连接层问题**（22:10–22:20 直连超时）：手环在链路被手机侧断开后（`GATT_CONN_TERMINATE_LOCAL_HOST`）蓝牙状态机可能卡住，直连超时直到删设备重配对。缓解：开关手环蓝牙或重启手环，避免频繁删设备（每次删设备 = 丢已存样本）。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.13-269-debug.apk`（`versionCode=269`）。
- 验证要点：连接后走动/甩手环几分钟，日志应出现 `realtime activity ... totalSteps=` 与差分样本 `stored N new activity samples`，App 图表出现 20 秒粒度的步数柱。

## 19. Dashboard 卡片与电量（269→270 版）

**269 版实时差分落库验证成功**：基线 5843 → 37+16+21 步 = 74 步入库（用户在图表页确认显示 74）。

**Dashboard/设备卡片步数为 0 的原因**：`DevicesFragment.RefreshTask` 只在 `coordinator.supportsStepCounter()==true` 时加载 DailyTotals 卡片数据。已实现返回 true。

**电量**：0x52 状态推送（每 5 分钟，utc+状态字段+末字节）末字节在 0x61-0x63（97-99%）波动，与 3.94V 满电吻合 → 确认为电量百分比。已实现解析并发布 `GBDeviceEventBatteryInfo`（`level` 是公有字段，不是 setter）。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.14-270-debug.apk`（`versionCode=270`）。
- 验证要点：设备卡片出现步数环形图（74 步）；设备详情电量显示 97-99%。

## 20. 整夜日志综合分析与 271 版修复（一加13T 官方 ROM）

换一加13T 后连接稳定、share 不崩溃——确认之前 reconnect 卡死是第三方 ROM 蓝牙栈问题。

**四个问题的根因与修复**：

1. **昨天 7000+ 步出现在图表**：跨天时手环在同一个 0x51 包里乱序发两条记录——先"今天 00:00 total=0"（计数器清零），再补"昨天 23:59:59 total=6805"（日结）。旧代码先重基线为 0，再把 6805 当增量入库。修复：**包内记录按 utc 排序后差分**（日结 6805-5917=888 正确入库，再由 total=0 重置基线）；另加 utc 回退防护。
2. **官方式"一次性拉取"**：A5 协议**没有主动拉取命令**（getStatisData 命令 0x14 等全走 LSA6SyncWorker，A5 的 sendRequest 直接 fail）。官方 App 历史数据来自**云端服务器**。等价物 = 手环日结补发（本条修复已正确处理）。
3. **sleep 数据空**：0x52 是"每 5 分钟实时状态推送"，不是历史睡眠明细。其结构：`52 | utc(4B) | 电量%(1B) | 未知(4B) | 心率(1B)`。整夜 utc 后第 1 字节恒定 60（与手环屏显 2/3 电量吻合），末字节 0-99 随活动波动 = **心率**。历史睡眠明细需手环批量推送（观察重连时机）或来自云端。
4. **电量忽高忽低**：270 版误把 0x52 末字节（实际是心率）当电量。修复：电量 = utc 后第 1 字节；**心率存入样本 heartRate 字段**（睡眠期间每 5 分钟一条心率数据，charts 可显示）。

**dedup 改进**：改为按 timestamp 精确查重（心率样本 utc 与活动样本交错，"大于最后样本"基线会误杀）。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.15-271-debug.apk`（`versionCode=271`）。
- 遗留：DB 中 12-09 23:59:59 有条 steps=6805 的错误样本（bug 产物），建议删设备重配对清空后重新积累，或忽略。

## 21. 0x52 语义修正（用户证据）与 Health Connect 触发链（271→272）

**用户质疑成立**：手环心率传感器默认不启用（绿灯不闪），用户未开启 → 0x52 末字节不可能是心率。

官方反编译确认：0x52 走 `upZippingData` 模式，数据进入 **`PedometerSleepData.addSleeps()`**：
- 结构：`52 | utc(4B) | 电量%(1B, 恒60) | 00 00 00 | ?(1B) | sleep值(1B)`
- `deltaUtc` × 5 = 300 秒 = 5 分钟推送间隔 ✓
- sleep 值 0-99：夜里 0-38（体动少），白天 84-99（活动多）→ **睡眠/体动原始值**
- 官方 App 本地不解析该值，直接上传云端（HistoryDataSyncProfiles 管同步进度）——语义只有乐心云端算法知道
- 271 版误存为 heartRate，272 版撤销：0x52 只发电量事件，sleep 值仅打日志

**Health Connect 写入触发链**（源码梳理）：

1. 设备 support 落库后调用 `GB.signalActivityDataFinish(device)` → 发 `ACTION_NEW_DATA` 广播（**我们此前从未调用，Ak102 等都有**）
2. `NewDataReceiver` 收到后检查：`HEALTH_CONNECT_ENABLED`（集成总开关）+ `HEALTH_CONNECT_SYNC_ON_EVENT`（事件同步开关，默认关）+ 设备地址在 `HEALTH_CONNECT_DEVICE_SELECTION`（勾选的设备列表）
3. 全满足 → 防抖 10 秒入队 `HealthConnectSyncWorker` → StepsSyncer 按分钟聚合样本写 HC

**手动 trigger 不生效的排查点**（按序）：
1. 设置 → Health Connect → 集成总开关是否开启（`HEALTH_CONNECT_ENABLED`，关着则 worker 直接 abort）
2. HC 设置里是否勾选了 LS Band 5（设备选择列表）
3. Health Connect 权限弹窗是否全部允许（写 Steps/HR 等）
4. 数据类型是否勾选（Steps 等）
- 272 版已接上 `signalActivityDataFinish`：手动 trigger 与自动同步都会正常工作，dashboard 卡片也会随落库自动刷新

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.16-272-debug.apk`（`versionCode=272`）。

## 22. 睡眠分类实现（273 版）与总结文档

- 0x52 体动值经用户 ground truth 校验（23:45 入睡 / 6:00 醒辗转 / 6:50 起）：6:04=58（辗转）、6:49=96（起床）清晰可见。
- 阈值：<20 深睡 / 20-50 浅睡 / 50-70 清醒躺床(AWAKE_SLEEP) / >70 活动；样本 steps=0、rawIntensity=原始体动值。
- Gadgetbridge 睡眠链路全自动：`DefaultSleepSessionProvider` → `SleepSessionSegmenter`（isSleep 样本进会话、清醒段>60min 或 steps>0 截断）→ 图表 + `SleepSyncer` 写 HC（带 stage）。
- `supportsSleepMeasurement=true` 开启睡眠卡片。
- dedup 查重条件加 rawKind（防 0x51/0x52 同秒互吞）。
- 综合文档：`乐心LS_BAND5逆向与实现总结.md`（全部发现+状态+待办）。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.17-273-debug.apk`（versionCode=273）。

## 23. HC 实际写入情况与卡路里/距离开关（273→274）

- HC 集成打通：权限授权 23 项 → initial sync 7 天回填 → 52 条 StepsRecord 写入；自动同步（SYNC_ON_EVENT）验证生效，每 5 分钟增量写入 5 条。
- HeartRateSyncer 丢弃 NOT_MEASURED 样本（"Dropped N out-of-range"），无害。
- SLEEP 类型：SleepSyncer 会话检测+写入（用户确认可见）。
- **卡路里/距离缺失根因**：ACTIVITY 分支里 ActiveCaloriesSyncer/DistanceSyncer 各有 coordinator 开关 `supportsActiveCalories`/`supportsActivityDistance`（默认 false）。274 版已开启，样本的 activeCalories/distanceCm（差分值）将写入 HC。
- "活动类型"（activity type）= HC 的 ExerciseSessionRecord（WORKOUTS 数据类型），需运动模式 workout 流——手环日常步数不产生 workout，故无 activity type，属预期。
- 手环→HC 的完整数据面（当前）：Steps ✓ / Sleep(stages) ✓ / ActiveCalories ✓(274) / Distance ✓(274) / HeartRate（需开监控）/ 其余类型硬件不支持。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.18-274-debug.apk`（versionCode=274）。

## 24. 睡眠确认窗口（274→275，方案A落地）

用户发现白天坐一会儿（12:09 值48、08:34 值47等）就被 273 版判成 Light sleep——单点低值无时间上下文直接落库是缺陷。

**实现（用户确认的方案A：确认后回填）**：
- 0x52 到达不再立即落库。低值（≤70）进内存缓冲
- 连续 3 个低值（约15分钟静止）→ 确认入睡 → 回填缓冲样本（按阈值分类）落库
- 确认前的任何高值（>70）→ 清空缓冲（"静止"只是坐着）
- 确认期内：值≤70 持续落库；值>70 记为 ACTIVITY 并结束确认期（分段器把短清醒段并入会话为 AWAKE_SLEEP stage）
- 下次入睡（含真午睡）需重新 3 低值确认
- 缓冲内样本间隔 >20 分钟视为失效重启窗口（容忍漏推）
- 每次重连（initializeDevice）重置确认状态，防止跨会话误判

用昨晚 ground truth 验证：23:59=19 → 00:04=0 → 00:09=0 第三个低值即确认回填，入睡判定几乎无损；今天中午 12:09=48 进缓冲、后续高值清缓冲 → 误判消失。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.19-275-debug.apk`（versionCode=275）。
- 代价：入睡判定有 15-20 分钟固有延迟（体动计物理极限，心率传感器关闭所致）。

## 25. 0x57 差分落库 + 用户档案接线（275→276，服务 FakeMeter HC 读取）

**0x57 差分落库（缺口填充策略）**：
- 0x57 快照按 utc 排序后相邻差分 = 小时增量（值仍是日累计）。
- 增量仅在"该小时内 DB 无 steps>0 样本"时落库（hourHasActivityCoverage 查询 [utc-3599, utc] 窗口）：在线时段保留 20s 实时粒度，离线时段获得小时级历史，不双计。
- 覆盖检查天然兼作重推去重（已存的缺口样本使其小时变"covered"）。
- 防护：负增量（跨天重置）仅重基线；间隔 >7200s（漏快照）跳过；零增量跳过；DB 查询失败按"已覆盖"处理（绝不冒险双计）。
- 断开重连的 0x57 洪流（覆盖过去几天）由此变成小时级步数分布。

**用户档案接线**：buildUserInfoCommand 不再硬编码 70kg/1.75m/10万步周目标：
- 体重 = ActivityUser.getWeightKg()（官方钳位 5..300kg）
- 身高 = getHeightCm()/100（钳位 0.5..3.0m）
- 周步数目标 = GB 日目标 × 7（协议帧是周语义）
- 档案空值时回退官方默认；性别/年龄不在 28 字节帧内，无法转发
- [23] 心率检测字节保持 1（实测它不控制传感器电源，改动有未知风险）

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.20-276-debug.apk`（versionCode=276）。
- FakeMeter 对接要点：StepsRecord 分钟粒度 [start,end)、dataOrigin 过滤包名 nodomain.freeyourgadget.gadgetbridge、最近 1-2 分钟记录可能被 upsert 修正。

## 26. 缺口填充摊开方案落地（276→277，FakeMeter 对接优化）

用户确认摊开方案并附加三条约束，全部实现：

- **① 余数守恒**：摊开为 60 条一分钟样本，steps/kcal(cal)/distance(m) 三个整数各自 整除+余数分摊前 N 分钟，小时总和精确等于 delta（距离按米摊再×100，线性不变）。
- **② 小 delta 退化**：deltaSteps < 60（GAP_SPREAD_MIN_STEPS）→ 单条样本放小时末尾（原行为）；覆盖检查 steps>0 正常工作，避免全零样本破坏重放去重。
- **③ 睡眠保护**：小时窗口内含 DEEP/LIGHT/AWAKE_SLEEP 样本 → 整小时放弃填充（分段器会因 steps>0 截断睡眠会话）。inspectHour() 一次查询同时返回 coverage+sleep 标志。
- 样本时间戳取每分钟 +30s（中点），规避 bucketByMinute 的"整点归前一分钟"规则，60 条精确映射 60 个分钟记录。
- DB 查询失败按 covered=true 处理（绝不双计）。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.21-277-debug.apk`（versionCode=277）。

## 27. 图表强度归一化与电量历史清理（277→278）

**277 验证**：GB 档案接线生效（weight=70.0kg height=1.78m weeklyGoal=56000，日目标8000×7）；0x57 小时基线正常；电量推送 91 条恒定 60%。

**24h 图 activity 不可见 + Activity 详情全绿方块——同一根因**：
- 图表强度轴是**归一化 0..1**（SleepStagesChartData.MAX_INTENSITY=1.0），各设备靠 `SampleProvider.normalizeIntensity()` 归一（Huami /256、Garmin /100、Ak102 /255、FitPro /2000）。
- 我们的 provider 原样返回 rawIntensity（20 秒步数差 1-48）→ 全部 ≥1 → 超出 Y 轴被裁剪 → 活动不可见；Activity 详情弹窗里全部顶格 → 实心绿方块。
- 修复：normalizeIntensity = rawIntensity/60f（走路 0.2-0.7，快走 0.8+，跑步顶格），与睡眠固定高度（0.10-0.25）同量级且更高，满足"activity 要像 sleep 一样明显"。

**睡眠样本违反图表约定**：
- 官方约定 sleep 样本 intensity=NOT_MEASURED(-1) → chartValueOf 走固定高度分支（deep 0.10/light 0.15/awake 0.25）。我们存的体动值 0-99 在 0-1 轴上语义错误（深睡=0 → 高度 0）。
- 修复：睡眠样本 rawIntensity 改为 NOT_MEASURED（体动原始值保留在日志/报告中）。

**电量忽高忽低**：
- 当前代码正确（payload[5]=60%，日志 91 条恒定 60%）。
- 图表乱跳 = **270 时代误解析的历史污染**（270 把 0x52 末字节=体动值当电量存入 BatteryLevel 表，夜间 0-38/白天 84-99 与截图完全吻合；273 起 payload[5]=60 正确）。
- 修复：一次性清理——initializeDevice 时按设备级 pref 守卫，删除该设备 2026-12-10 09:53 CST（BOGUS_BATTERY_CUTOFF_UTC=1796866412，273 首次正确推送时刻）之前的全部 BatteryLevel 行。
- 编译修复：SharedPreferences import；此版 greenrobot delete builder 返回 void。

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.22-278-debug.apk`（versionCode=278）。

## 28. rawIntensity 列缺失（图表平线真根因）+ 睡眠收紧 + 对账补差额（278→279）

**图表平线真根因（像素级测量定位）**：对 24hr 截图逐像素测量——睡眠块顶部 y=1856/1886，恰好等于固定高度 0.15/0.10 的像素位置；绿色"平线"恒定在 y=2097.5，**恰好等于 y(0)**（网格线间距 317.5px = 0.2）。即所有活动样本强度=0。
根因：`AbstractActivitySample` 基类的 `setRawIntensity()` 是**空操作**，只有 DAO 表声明了列才会被生成的实体覆盖。建表时（抄 Ak102 模板漏了一行）**LSBand5ActivitySample 表没有 rawIntensity 列** → 强度从未入库，读回恒为默认值。睡眠块正常纯属侥幸（基类默认值 -1 恰好命中官方固定高度分支）。Goals 步数/HC 写入正常是因为用的是 steps 等其他列。
修复：GBDaoGenerator 表定义补 `SAMPLE_RAW_INTENSITY`（与 Ak102 一致）+ Schema 163→164 + `GadgetbridgeUpdate_164`（ALTER TABLE ADD COLUMN INTEGER NOT NULL DEFAULT -1；旧行 -1 → 旧睡眠行保持固定高度，旧活动行强度本来就没存过）。

**睡眠判定收紧**（8点/10点躺床半小时误判）：
- 确认条件 3 连 → **6 连且全部 ≤50**（睡眠带；躺床玩手机的 40-70 波动很难连续 30 分钟全压在睡眠带）→ 30 分钟确认
- 新增清醒退出：确认后连续 6 个样本落在 51-70（清醒躺床带）→ 结束睡眠期
- 代价：入睡判定延迟 15→30 分钟

**0x57 对账补差额**（17:00-17:49 运动步数 1189 步被吞 + App 重启丢小时增量）：
- 旧逻辑"小时有样本即跳过"对部分覆盖小时（断连尾巴）过于保守 → 全丢
- 新逻辑：小时差额 = 快照差分 − 该小时已存(steps/kcal/dist)之和；最后一条样本距快照 <2 分钟视为全覆盖跳过（幂等）；差额 >0 时在未覆盖窗口内均匀摊开（分钟中点时间戳，余数守恒）
- 0x57 基线持久化到设备偏好，App 重启恢复（否则重启后到下一个整点快照间的增量全丢）
- 全离线小时 → 差额=全量 ✓；部分覆盖尾巴 → 补差额 ✓；全覆盖 → 跳过 ✓，统一逻辑

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.23-279-debug.apk`（versionCode=279）。
- 注意：rawIntensity 列是 279 起新增，**历史活动样本的强度无法追补**（当时就没存），今天起正常。

## 29. HC SpeedRecord 写入（279→280，服务 FakeMeter 速度曲线）

- 新增 `SpeedSyncer.kt`：与 StepsSyncer 同构（分钟桶、确定性 clientRecordId `gb-speed-{厂商}-{型号}-{分钟结束epoch}`、1 小时重发回补 upsert）。
- 速度来源：分钟内样本 distanceCm 之和 → 距离米数 ÷ 60s = m/s（Velocity.metersPerSecond）；上限 10 m/s（36 km/h）防脏数据；距离为 0 的分钟跳过。
- 挂接：HealthConnectUtils ACTIVITY 分支、与 DistanceSyncer 同一 supportsActivityDistance 开关；ACTIVITY 权限集补 WRITE_SPEED（WORKOUTS 集里本就有，用户 23 项授权时已授予，无需重新授权）。
- HC SDK 1.1.0 的 SpeedRecord.Sample 是双参 (Instant time, Velocity)——反编译 aar 确认后修正（新版 SDK 才有 start/end 三参）。
- 语义注意：速度=分钟平均速度；缺口摊开分钟的"速度"是均匀假设值（FakeMeter 侧有 SpeedRecord 优先 > 推断 > 步频模型 三级回退即可）。
- Speed zones 图不受影响（纯显示层，数据源不变）。
- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.24-280-debug.apk`（versionCode=280）。

## 30. 分类步频化 + 图表跨间隙断开 + 重连积压摊开（280→281）

**① 分类步频主导**（StepAnalysis，GB 原版逻辑修改）：
- 判定改为：spm > 120 → RUNNING（设置项可调）；spm ≥ 50 → WALKING（新设置项 chart_list_min_steps_per_minute_for_walk，默认 50，图表设置里可调）；HR>90 且强度>15 → EXERCISE；其余 ACTIVITY
- 解决"3 分钟 180 步（步频 60）的真步行被判 ACTIVITY"；总步数阈值 200 废弃
- 热量不受影响（手环算的，与分类无关）
- 已知限制：离线积压摊平步速（如 16:08-16:28 原地跑步 557 步摊成 28spm → WALKING）是数据源限制，摊开也恢复不了真实瞬时步频

**② daySpec 跨间隙断开**（SleepStagesChartData，GB 核心图表文件）：
- 相邻样本间隙 >30 分钟 → 面积在间隙两侧垂直断开，不再线性插值
- 消除"跑步结束后绿色楔形斜坡滑到晚上 22 点"和"睡眠曲线跨间隙斜坡"伪影——间隙里本来就没有数据，连线必然是假的
- 对官方设备也是改进（间隙只出现在真正无数据处）

**③ 重连积压摊开**（LSBand5Support）：
- initializeDevice 时捕获上一会话结束位置（lastRealtimeUtc/baseTotal）
- 新会话第一条 0x51 推送的累计 delta = 断连积压，摊到 (上次样本, 重连时刻] 窗口（分钟中点、余数守恒，复用 buildGapSamples）
- 约束：窗口 >2h 留给 0x57 小时对账；窗口含睡眠样本跳过；已存和扣除（与 0x57 对账天然互斥不双计——对账减已存和）
- App 重启场景不摊（prevSession 为空），由 0x57 对账（基线已持久化）覆盖
- inspectHour 泛化为 inspectWindow(start, end)

- 新 APK：`Gadgetbridge-LSBand5-A5-v2026.11.25-281-debug.apk`（versionCode=281）。
