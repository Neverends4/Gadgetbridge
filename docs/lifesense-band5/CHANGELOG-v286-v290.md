# v285 → v290 变更汇总（2026-11-29 → 2026-12-24）

本文件汇总 `lifesense-band5` 分支自上一个公开版本 **v285**（2026.11.29 / 285）以来的全部代码变动、问题根因与验证结果。

## 总览

| 版本 | versionName / Code | 主题 |
|---|---|---|
| v286 | 2026.11.30 / 286 | FCC8 电量电压特征测试探针 |
| v287 | 2026.12.1 / 287 | 真实电量（FCC8），清理 60% 假电量 |
| v288 | 2026.12.2 / 288 | 去掉 120s 覆盖捷径；睡眠感知小时桶缺口填补 |
| v289 | 2026.12.3 / 289 | 摊开样本时间戳严格落在窗口内 + 落库不覆盖已有样本 |
| v290 | 2026.12.4 / 290 | 睡眠感知碎片桶修复；HC ACTIVITY 游标回退与一次性升级修复 |

源码差异统计（v285 → v290，4 个文件，+577 / −66）：

- `app/build.gradle.kts`
- `devices/lifesense/LSBand5Constants.java`
- `service/devices/lifesense/LSBand5Support.java`
- `util/healthconnect/HealthConnectUtils.kt`

对应补丁：`patches/lifesense-band5-v290.patch`（累计）与 `patches/lifesense-band5-v285-to-v290.patch`（增量）。

---

## v286（2026.11.30 / 286）— FCC8 电量探针

- `addSupportedService(FCC0)`，`initializeDevice` 读取 `FCC8` 特征并在 `onCharacteristicRead` 打印原始字节。
- 实测 `FCC0` 特征：`fcc6`(write) / `fcc7`(indicate) / `fcc8`(read)；`FCC8` 返回 9 字节：
  `MAC(6) + flag(1，0 正常 / 1 充电) + voltage mV(2，大端)`；实测 flag=00、电压=0x0E92（3730 mV）。

## v287（2026.12.1 / 287）— 真实电量

- `0x52` 不再发送假电量：此前 `payload[5] = 0x3C` 实为 `upZippingData` 的 `deltaUtc`，被误当 60% 电量写入。
- FCC8 为主：解析 flag + mV，合理范围 2500–4600 mV，3.6–4.1V 线性映射 0–100%；`GBDeviceEventBatteryInfo` 携带 level / state(Charging/Normal) / voltage；连接时读一次 + Handler 每 15 分钟轮询，`dispose` 清除回调。
- `0x51`/`0x57` 记录末字节保留电压兜底（`mV = 1600 + 10 * b`，state UNKNOWN，按值去重）。
- 一次性清理 v273–v286 恒定 60% 假电量（`purgeConstant60BatterySamples`，设备级 pref `lifesense_constant60_battery_purged`）。

## v288（2026.12.2 / 288）— 对账修正与睡眠感知填补

- 删除对账的 120s "已覆盖" 捷径：它会在最后一个已存样本靠近快照末尾时吞掉真实欠步（如 06:58 距快照 115s 时丢掉 34 步、11:59:38 时丢掉 22 步）；改为只以 `owedSteps <= 0` 作为覆盖判定与重推去重。
- 新增 `buildSleepAwareGapSamples`：多小时/多整点 span 按整点分桶，只排除包含睡眠样本的桶，把欠额按未覆盖时长比例分摊到其余桶（余数守恒）；避免单个睡眠样本把整段 195 步欠额整体丢弃。
- `trySpreadBacklog` 的睡眠感知分支同步复用该逻辑。

## v289（2026.12.3 / 289）— 时间戳碰撞修复

- `buildGapSamples` 时间戳严格限制在 `(lastSampleUtc, utcSeconds]`：
  - 首分钟中点 `<= lastSampleUtc` 时钳到 `lastSampleUtc + 1`（修复 08:47:30 摊开样本与 13 步实时样本同秒，`insertOrReplace` 覆盖导致净丢 10 步）；
  - 末分钟中点 `> utcSeconds` 时钳到 `utcSeconds`，避免落到窗口结束后被下一次实时样本覆盖；
  - `utcSeconds <= lastSampleUtc` 的退化窗口把欠额放到 `lastSampleUtc + 1`。
- `persistSamples` 写入前查重避让：同时间戳且内容相同视为重复跳过；不同数据占用时向后探测 1–60 秒内空闲秒写入并记录 warn，不再覆盖已有样本；极端无空位才告警跳过。

## v290（2026.12.4 / 290）— 睡眠感知碎片桶与 HC 游标修复

- `buildSleepAwareGapSamples`：
  - 过滤权重 `< 60s` 的非睡眠桶（span 从 `HH:59:59` 起会产生 1 秒首桶，若其余小时都含睡眠，这 1 秒桶会独占全部欠额）；
  - 若只剩这种碎片桶且确实存在非睡眠窗口，把欠额放到 `spanEnd`。修复 07:00 对账的 31 步被集中放到 03:00:00 的问题。
- `HealthConnectUtils.rewindActivitySyncState(gbDevice, earliestTimestampSeconds)`：
  - 把该设备 `ACTIVITY` 同步状态游标回退到最早时间戳之前（`millis - 1s`，下限 2015-01-01）；
  - 设备驱动的 `persistSamples` 在成功写入且包含早于当前 120 秒的步数样本时调用它，再 `GB.signalActivityDataFinish()` 触发同步。
  - 根因：HC 同步是单向游标 + 1h `lateSampleLookback`，GB 在数小时前回填的样本（如 03:00:00 的 31 步）永远不会被重新读取，导致 GB 比 HC/FakeMeter 永久多 31 步。
- 升级一次性修复（pref `lifesense_hc_rewind_v290_done`）：首次连接时把 ACTIVITY 游标退到最近 36 小时内最早的步数样本，补齐历史缺口；分钟级 `clientRecordId` 幂等 upsert，不会重复计数。

## 验证

2026-12-24 → 2026-12-27 多日实测：

- 夜间睡眠分段、日间步数、HC/FakeMeter 读取均正常；
- 日终 23:30 左右与 HC/FakeMeter 的步数差异仅剩数步（可忽略）；
- 08:47 时间戳覆盖、03:00 步数错位与 HC 永久少 31 步问题不再复现。

## 已知遗留

- 跨整点的断连积压仍跳过即时摊开，留给下一整点 `0x57` 快照对账，最长滞后约 1 小时（设计取舍，防止跨整点均匀摊开造成净多计）。
- 熬夜/跨午夜负 delta 仅重设基线不补数；>6h 快照缺口仍跳过。
- 睡眠阈值/时段门控与步频分类为启发式，仍有误判可能。
