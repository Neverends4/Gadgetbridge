# 乐心 LS BAND 5 协议分析与 Gadgetbridge 实现总结

_更新：2026-12-27 | 当前版本：2026.12.4 (versionCode 290)_

本文档汇总从 2026-11-25 至今的协议分析发现与实现状态。协议细节的完整分析过程见
`LSBand5_A5协议分析报告.md`（30 节逐版日志分析）。

## 1. 设备与连接

- 设备：乐心手环 5（LS BAND 5），MAC `<device-mac>`，hw `H1004`，fw `T211`，固件版本串 `431B2T21H100P`
- GATT：服务 `A500`；`A501`（Indicate，手环→手机）、`A502`（Write，手机→手环）、`A503`（Notify，手环→手机）；`FCC0` 服务（`fcc6` write / `fcc7` indicate / `fcc8` read，`fcc8` 返回 MAC(6)+flag(1)+mV(2) 真电量电压）；另有 `A700`(DFU)/`3802`/`180A`/`180D`
- 配对：官方首次绑定走随机数配对（手环屏显 6 位数字→App 输入确认，防绑错设备）；**日常同步不需要配对**——同步流水线无身份验证，只校验认证帧格式。Gadgetbridge 的"重新配对"仅是系统级重连，从未走过乐心配对协议
- 踩坑：某些第三方 ROM 的蓝牙栈会导致手环状态机卡死（直连超时需删设备重配对）；官方 ROM 正常

## 2. A5 帧协议（核心发现）

### 2.1 帧结构

```
packetSerial(2B) + totalLength(1B) + frameSeq(1B) + [commandVersion] + payload + crc32(4B)
```

- `commandVersion`：`AA01`（官方硬编码 expected 值），前置在 payload 前
- CRC32：多项式 `0xEDB88320`，初值 0，无终异或，**覆盖 [commandVersion]+payload**
- 分帧（官方 encodePackage）：数据+CRC 一起切，帧 1 = serial(2)+len(1)+seq(1)+16B；帧 2..n = seq(1)+19B。**单帧 ≤20 字节（BLE MTU 23-3）**——超过会静默截断（266 版教训）
- 手环分帧的 padding：不足部分补 0x00

### 2.2 手机→手环 命令（A502）

| 命令 | 格式 | 说明 |
|---|---|---|
| 认证响应（回 login FE） | `01 + unix时间戳(4B BE) + 时区码(1B) + 02`，前置 AA01 | 时区码 = `getTimezoneCode`：`(偏移分钟/15)+48`，UTC+8 → `0x50`。**注意与小时偏移 08 的区别** |
| 0x50 用户信息（28B） | `[0]=0x50, [1..4]=utc, [5..8]=体重float, [9..12]=身高float, [13]=目标类型, [14..17]=周目标, [18..21]=0(clearData), [22]=0, [23]=心率检测开, [24..27]=心率禁用窗口` | 收到手环 0x50 后回复 |
| 普通 ACK | `命令字节 + 0x01`（2B） | 回 0x51/0x52/0x57 等 |
| 0x52 ACK | 同上 | |

### 2.3 手环→手机 命令（A501/A503）

**A501/A503 都要开通知**（官方开 A501+A502+A503 三个；0x50 走 A501，数据走 A503）。

| 命令 | 内容 | 间隔 |
|---|---|---|
| `FE` login request | `AA01 + FEFE + 16B 挑战数据`，2 帧分包 | 连接后；未认证每 7 秒重发，21 秒踢线 |
| `0x50` 设备信息 | `50 + MAC(6B) + 型号串ASCII` | 认证成功后发一次；未响应每 4 秒重发，13 秒踢线 |
| `0x51` 实时活动 | 19B/条：`steps(3) utc(4) exAmount(2 sfloat) calories(4 float) exerciseTime(2) distance(2) status(1) voltage(1)` | **值为当天累计**；数值变化时约每 20 秒推 |
| `0x57` 小时归档 | 同 0x51 结构 | 整点推送；值也是**当天累计**（勿当小时增量落库！） |
| `0x52` 睡眠/状态 | `52 + utc(4) + 常数0x3C(1, 非电量) + 00 00 00 + ?(1) + 睡眠体动值(1)` | 每 5 分钟；deltaUtc×5=300s |

**0x51/0x57 记录字段细节**（"pedometerMeasurementPerTime" 模式）：
- sfloat：首 nibble 有符号指数（>7 减 16），余 3 hex 尾数
- float：首字节（有符号）指数，余 3 字节尾数
- status：bit7-5 运动强度、bit4-3 睡眠状态、bit2-0 电量格（固件实测未填 00）
- voltage：`b/100 + 1.6` V（3.94V 满电）

**0x52 关键澄清**（按实际作息对照校验）：末字节是**睡眠体动值 0-99**（`PedometerSleepData.addSleeps`），**不是心率**（心率传感器未开启时无心率数据；体动值夜里 0-38、活动时 84-99）。官方 App 本地不解析该值，直接上传云端。

**跨天行为**：00:00:00 手环在**同一包内乱序发两条**——先"今天 00:00 total=0"（计数器清零），再补"昨天 23:59:59 全天日结 total=N"。

### 2.4 主动拉取

A5 协议**没有主动拉取历史数据的命令**（`getStatisData` 命令 0x14 等全部属于 A6 协议，`sendRequest` 检查 `instanceof LSA6SyncWorker`）。官方 App 的历史数据来自**乐心云端**。手环侧的补数机制 = 跨天日结补发 + 断连后重推未同步数据。

### 2.5 心率监控

- 命令存在：`PUSH_HEART_RATE_DETECTION_PEDOMETER(109)` + `getPedometerHeartDetectionCommand(HeartRateDetectionMode)`；也可经 0x50 用户信息帧 `[23]` 标志 + `[24..27]` 禁用窗口控制
- 硬件：0x180D 标准心率服务存在；传感器默认不启用（绿灯闪烁=开启），开启后续航 10天→3-4天
- 状态：未实现（后续可做 UI 开关按需开启）

## 3. Gadgetbridge 实现状态

| 功能 | 状态 | 说明 |
|---|---|---|
| 设备识别/配对 | ✅ | `LS_BAND_5` 类型 + 名称匹配 |
| 登录握手 | ✅ | AA01+时区50+CRC，分帧 |
| 0x50 → 用户信息响应 | ✅ | 28B 默认用户（70kg/1.75m/10万步） |
| 0x51 实时步数差分落库 | ✅ | 包内按 utc 排序差分（跨天日结正确入账）；utc 回退防护 |
| 0x52 睡眠分类落库 | ✅ | 阈值：<20 深睡 / 20-50 浅睡 / 50-70 清醒躺床 / >70 活动；ground truth 校验（6:04=58 辗转、6:49=96 起床） |
| 电量事件 | ✅ | v287 起走 FCC8 读取（flag+mV，3.6–4.1V→0–100%，连接读一次+15min 轮询）；0x51/0x57 电压字节兜底；旧 60% 假电量一次性清理 |
| 睡眠会话自动分段 | ✅ | `DefaultSleepSessionProvider` + `SleepSessionSegmenter` 从样本 rawKind 推导 |
| dashboard 步数卡片 | ✅ | `supportsStepCounter=true` |
| 睡眠卡片 | ✅ | `supportsSleepMeasurement=true` |
| 数据变更信号 | ✅ | 落库后 `GB.signalActivityDataFinish()` → dashboard 刷新 + HC 自动同步 |
| 0x57 归档 | ✅ 对账 | 值为当天累计；差分后只补欠额（`owed = 快照差 − 窗口内已存和`），分钟摊开，支持多小时 span |
| HC 步数/卡路里/距离/速度写入 | ✅ 实测通过 | Steps/ActiveCalories/Distance/Speed 走通用 ActivitySample 路径；v290 增加回填样本后的 ACTIVITY 游标回退，避免 HC 永久漏步 |
| HC 睡眠写入 | ✅ 机制就绪 | SleepSyncer 从 SleepSessionProvider 检测会话+阶段 |
| 睡眠感知对账 / 时间戳避让 | ✅ v288–v290 | 睡眠桶排除 + 碎片桶兜底；摊开时间戳严格在窗口内，落库不覆盖既有秒样本 |
| 心率监控 UI 开关 | ⏳ 讨论中 | 协议命令存在（109/用户信息帧[23]），可行路径：DeviceSpecificSettings 加开关 preference → 发命令 |
| 睡眠明细批量（0x83/0xCE） | ⏳ 观察 | 官方批量睡眠格式已分析（utc+remainCount+count+1B值循环），等手环推送时机 |

## 4. 关键教训（按踩坑顺序）

1. `performInitialized()` 在 INITIALIZING 状态会被 `CheckInitializedAction` 取消后续写入 → 用 `createTransactionBuilder().queue()`
2. 38B 单帧被 BLE MTU 静默截断至 21B → 必须按官方 20B 分帧
3. 0x57/0x51 的值都是**当天累计**，直接落库会让图表爆表——必须差分
4. 手环跨天包内乱序（今天 0 → 昨天日结），必须按 utc 排序差分
5. 0x52 末字节不是心率（传感器未开）——以实际作息作 ground truth 是校验协议假设的最强工具
6. `GBDeviceEventBatteryInfo.level` 是公有字段，无 setter
7. `DaoSession` 在 `nodomain.freeyourgadget.gadgetbridge.entities` 包
8. 删设备重配对 = 新 Device id = 旧样本全部"丢失"（仍在 DB 但查不到）——尽量少删
9. 落库后必须 `GB.signalActivityDataFinish()`，否则 dashboard 不刷新、HC 永不自动同步
10. v287：电量不要猜字节——`0x52` 的 0x3C 是常数，真电量在 FCC8（MAC+flag+mV）；错误常量电量要用设备级 pref 一次性清理
11. v288/v290：睡眠感知填补别按整小时大桶直接占有欠额；`HH:59:59` 起点会拆出 1 秒碎片桶，必须过滤 <60s 桶或兜底放到 span 末尾
12. v289：`insertOrReplace` 主键是 `(timestamp, deviceId)`，摊开样本时间戳必须严格落在 `(lastSampleUtc, utcSeconds]`，落库前查重避让，否则会覆盖实时样本
13. v290：HC 同步是单向游标 + 1h 晚到回看；GB 向过去回填样本时必须调用 `rewindActivitySyncState` 回退 ACTIVITY 游标，否则 GB 比 HC/FakeMeter 永久多出回填步数

## 5. 待办

- [x] HC 集成与 FakeMeter 验证（v290 后多日测试通过，日终差异仅数步）
- [ ] 心率监控 UI 开关（DeviceSpecificSettings + 命令 0x6D + 0x50 帧 [23] 位）
- [ ] 0x52 睡眠阈值随多晚数据微调（当前 <20/50/70）
- [ ] 0x83/0xCE 批量睡眠明细解析（若手环推送）
- [ ] 清理 DB 遗留错误样本（12-09 23:59:59 的 6805 步；删设备重配对即可）

## 6. 运动模式待观察（2026-12-10 实测观察）

- 手环可自动识别健走/跑步；其他运动（游泳/自行车/椭圆机/瑜伽/球类等）需官方 App 手动触发。
- 协议侧已知结构（PatternBuilder + PacketProfile）：RUNNING_STATUS_DATA(114)、RUNNING_HEART_RATE_DATA(115)、RUNNING_CALORIE_DATA(127)、SWIMMING_LAPS(100)、SPORTS_PACE_DATA、SPORTS_HEART_RATE_DATA、SPORTS_CALORIE_DATA；官方解析模式 20+ 种（runningStatus/healthWalking/CyclingData/SwimmingData/BasketballData/FootballData/BadmintonData/VolleyballData/PingPongData/YogaData/TaijiData/EllipticalData/BodyBuildingData/FitnessDanceData/AerobicSportData/GamingData/IndoorRunData 等）。
- **待办**：触发运动模式并取得日志后 → 解析运动数据流 → 生成 Gadgetbridge workout → RecordedWorkoutSyncer 写 HC（带标准 activity type）。

## 7. HC 活动类型说明

- HC 的 activity type 是 Android SDK 标准枚举 `ExerciseSessionRecord.EXERCISE_TYPE_*`（约 60 种），游泳/自行车/椭圆机/瑜伽/球类等全部是**标准类型**，非自定义。
- Gadgetbridge 已有完整的 ActivityKind→HC ExerciseType 映射表（WorkoutSyncerUtils.mapActivityKindToExerciseType，60+ 活动）。
- 乐心协议运动模式 ↔ HC 标准类型对应（预期）：游泳→SWIMMING_POOL、自行车→BIKING、椭圆机→ELLIPTICAL、瑜伽→YOGA、篮球→BASKETBALL、羽毛球→BADMINTON、乒乓→TABLE_TENNIS、力量训练→STRENGTH_TRAINING 等。

## 8. 睡眠：0x52 阈值分类 vs 0x83 批量明细

- 现有（273+）：0x52 体动值（0-99，5分钟粒度）→ 自定阈值（<20 深睡/20-50 浅睡/50-70 清醒/70+ 活动）→ 分段 → HC。**启发式**，语义非官方。
- 0x83/0xCE 批量：官方睡眠推送通道（`pedometerSleepData` 模式：utc+remainCount+count+每字节一值循环），值是**官方睡眠状态编码**（toSleepStatus: 低7位=状态, bit7=标志），语义权威。粒度可能更细。
- 推送时机未知（昨晚常连接未见）；等手环推送后可升级为官方语义分类，替换阈值方案。
