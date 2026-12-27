> **免责声明**
> 本项目是非官方、社区性质的 Gadgetbridge 适配分支，与乐心 / Lifesense 无任何关联，未获其认可或赞助。Lifesense、LS Band 5 等名称是其各自权利人的商标，此处仅用于说明兼容设备。本项目不包含厂商固件、官方客户端安装包或任何厂商专有代码，仅供个人使用与互操作性研究，按现状提供，不附带任何明示或暗示的担保。

# Lifesense LS Band 5 × Gadgetbridge（非官方适配）

本仓库保存 **乐心 LS Band 5（A5 协议）接入 Gadgetbridge** 的改动、协议分析资料和实现中遇到的问题与经验，供以后接入类似手环时参考。本项目是独立的非官方实验性适配，不以上游合并为目标，也不保证跟进上游更新。

## 仓库结构

基线上游：Codeberg `Freeyourgadget/Gadgetbridge` `bd56cf310`（2026-11-24，versionName 2026.11.1）。

| 分支 / 标签 | 内容 |
|---|---|
| **`lifesense-band5`（默认）** | 当前最新代码 **v290**（2026.12.4）+ `docs/` + `patches/`。首个提交为基于 `bd56cf310` 的 v285 完整代码改动，第二个提交为 v286→v290 的全部改动、文档与补丁。查看实现结构从这里开始。 |
| `master` | 上游 Codeberg 镜像（2026-12-19，2026.12.0/258），仅供对照或未来从新版开分支。 |
| `archive/v257-v285-raw` | 开发过程的原始 40 个 commit（含版本递增与调试中间态），仅作历史查证，不要在其上开发。 |
| tag `v290` | 对应 `lifesense-band5` 的 v290 源码快照；Release 附件带 `Gadgetbridge-LSBand5-A5-v2026.12.4-290-debug.apk`。 |
| tag `v285` | 上一公开版本（2026.11.29 / 285）；Release 附件带 `Gadgetbridge-LSBand5-A5-v2026.11.29-285-debug.apk`。 |

补丁：
- `patches/lifesense-band5-v290.patch` — **累计补丁**（相对 `bd56cf310`，含 v285→v290 全部源码改动，不含 docs/patches）。
- `patches/lifesense-band5-v285-to-v290.patch` — 增量补丁（只含 v285→v290，4 个文件，+577/−66）。
- `patches/lifesense-band5-v285.patch` — 历史版本补丁（v285 快照，保留备查）。

以后若要把本改动移植到新版上游：

```bash
git checkout -b feature/lifesense-band5 upstream/master   # upstream = codeberg URL
git apply -3 patches/lifesense-band5-v290.patch
# 冲突预期仅在：GBDaoGenerator(schema)、DeviceType、两个 strings.xml
```

注意：上游已把 Schema 推进到 165（并已有自己的 `GadgetbridgeUpdate_164`），移植时本项目补丁里的 Schema 164 / `GadgetbridgeUpdate_164.java` 要**重新编号为当时最新版本 +1**。

## 版本与改动地图

当前版本号：`versionName 2026.12.4` / `versionCode 290`（已包含在 `lifesense-band5` 分支的 `app/build.gradle.kts` 中；后续在 GitHub 上出包请继续使用自定义且 ≥291 的 versionCode，避免覆盖安装失败）。

| 文件 | 作用 |
|---|---|
| `devices/lifesense/LSBand5Constants.java` | GATT UUID：A500 服务、A501 indicate、A502 write、A503 notify；FCC0 服务 / FCC8 读电量电压 |
| `devices/lifesense/LSBand5Coordinator.java` | 设备识别/配对/能力/设置界面/偏好项声明 |
| `devices/lifesense/LSBand5SampleProvider.java` | `LSBand5ActivitySample` 数据访问（按天/时间窗查询） |
| `service/devices/lifesense/LSBand5Support.java` | **核心驱动**：A5 握手/分帧/AA01/CRC32、0x50–0x57 收发与 ACK、实时差分、真实电量、睡眠门控、0x57 对账、积压摊开、落库与时间戳避让 |
| `model/DeviceType.java`、`devices/generic_hr/GenericHeartRateCoordinator.kt` | 设备注册锚点（LS_BAND_5）与 HR 基类 open 化 |
| `GBDaoGenerator/.../GBDaoGenerator.java`、`database/schema/GadgetbridgeUpdate_164.java` | 新表 `LSBand5ActivitySample`（Schema 164）及 `rawIntensity` 补列迁移 |
| `util/healthconnect/HealthConnectUtils.kt`、`HealthConnectPermissionManager.kt`、`syncers/SpeedSyncer.kt` | Health Connect 接入、速度记录（分钟桶）、回填样本后的 ACTIVITY 游标回退 |
| `activities/charts/StepAnalysis.java` | 活动分类：会话平均步频 → RUNNING/WALKING/ACTIVITY |
| `activities/charts/sleep/SleepStagesChartData.kt` | 睡眠分期图跨缺口（>30 分钟）断开 |
| `activities/SettingsActivity.java`、`ChartsPreferencesActivity.java`、`res/xml/charts_preferences.xml`、`res/values*/strings.xml` | 睡眠判定窗口、步频阈值等设置项与文案 |
| `activities/debug/MainDebugFragment.kt`、`Logging.java` | 调试输出与日志目录回退（本机环境辅助改动） |
| `app/src/test/.../BluetoothNameTest.java` | 名称映射测试 |

## 协议与数据流要点

- 手环使用私有 **A5 推送模型**，**不存在历史拉取命令**（A6 worker 的 `getStatisData` 等只属于 A6 系设备，LS Band 5 没有 A6xx GATT 服务）。LS Band 5 不提供 A6 服务，无需再尝试 A6 路径。
- `0x51`：实时活动推送（约 20 秒），字段是**当日累计**步数/热量/距离，App 侧做差分落库；跨天包内乱序按 utc 排序。
- `0x52`：每 5 分钟睡眠体动值（0–99）；**不是心率、也不含电量**。按数值分档（<20 深睡、20–50 浅睡、50–70 清醒、>70 活动）；睡眠确认：默认夜间 22:00–08:00 需 6 连 ≤50，窗外需 8 连；确认后的会话不被时段门控切断。
- `0x57`：整点小时快照（也是当日累计）；用于断连缺口对账（`owed = 快照差 − 窗口内已存和`，只补不扣）；支持最多 6h 的多小时缺口（v284）。
- 电量：`FCC0` 服务下 `FCC8` 特征可读，9 字节 = MAC(6) + flag(1，0 正常/1 充电) + 电压 mV(2 大端)；3.6–4.1V 线性映射 0–100%，连接时读一次并每 15 分钟轮询（v286 探针，v287 正式实现）。`0x51`/`0x57` 末字节保留为 `1600 + 10*byte` mV 兜底。v273–v286 写入的恒定 60% 假电量已由一次性清理移除。
- 断连重连：捕获上一会话最后累计位置，把首包 delta 摊到断连窗口；**窗口跨整点不摊开**，留给 0x57 对账（否则均匀摊开 + 只补不扣会造成净多计）。
- 窗口统计统一用**半开区间 `(winStart, winEnd]`**，样本查询起点 `+1`，否则边界样本会被重复计入已存和，吞掉积压步数（v285 修复）。
- 睡眠感知对账（v288/v290）：多小时 span 按整点分桶，只排除含睡眠样本的桶；低于 60 秒的碎片非睡眠桶不再单独占有全部欠额，若只剩碎片桶则把欠额放到 span 末尾（修复 31 步被丢到 03:00:00 的问题）。
- 时间戳安全（v289）：摊开样本时间戳严格落在未覆盖窗口 `(lastSampleUtc, utcSeconds]`；落库前若目标秒已被不同数据占用则向后寻找空闲秒，绝不 `insertOrReplace` 覆盖已有样本。
- Health Connect 游标（v290）：ACTIVITY 同步是单向游标 + 1h 晚到回看；当 GB 在较老时间戳回填步数样本时自动把 ACTIVITY 游标退到最早回填样本之前，再触发 HC 同步（分钟 `clientRecordId` 幂等 upsert）；升级后首次连接有一次 36h 范围游标回退修复历史缺口。
- 手环单连接外设；两台手机同时连会互相踢掉。Doze 会冻结后台导致夜间断链——需要系统层后台豁免（ColorOS 关闭电池限制/锁卡片），App 侧无法根治。

## 文档索引（`docs/lifesense-band5/`）

- `LSBand5_A5协议分析报告.md` — 基于官方 Android 客户端 4.10.1 的协议分析：命令/帧/字段/CRC 规格与逐版验证记录
- `LSBand5_协议分析与实现总结.md` — 驱动实现结构、协议要点与设计取舍
- `LS_BAND_5_项目经验总结与Fork准备.md` — 版本演进与实现经验（§8 的初始归档计划已被本 README 取代）
- `CHANGELOG-v286-v290.md` — v285→v290 的逐版本差异汇总（电池、睡眠感知对账、时间戳碰撞、Health Connect 游标）

> 改名说明：早期版本的两份协议文档已分别更名为 `LSBand5_协议分析与实现总结.md`、`LSBand5_A5协议分析报告.md`。

## 已知局限

- 睡眠体动值在断链期间无历史可补（夜间断连会丢睡眠段）。
- 白天“醒着没动”不落样本，24h 图表现为空白（与上游 GB 行为不同，属于协议/设计取舍）。
- 睡眠阀值/时段门控和步频分类均为启发式，马桶久坐等场景仍有误判可能。
- Health Connect 同步为分钟桶（步数/热量/距离/速度），睡眠无体动值。
- `StepAnalysis` 的 ACTIVITY 是所有有步数会话的兜底分类；卡路里始终由乐心固件计算，不受分类影响。
- 跨整点的断连积压要等到下一个整点 0x57 快照才对账，最长滞后约 1 小时；日终 23:30 与 HC/FakeMeter 通常仅差几步（可忽略）。

## 许可

- 代码：遵循仓库根目录 `LICENSE`（AGPL-3.0），并保留上游版权声明。
- 文档（`docs/lifesense-band5/`）：除特别说明外，采用 CC BY-SA 4.0。
