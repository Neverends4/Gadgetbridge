# Lifesense LS Band 5 × Gadgetbridge（个人档案）

本仓库保存我对 **乐心 LS Band 5（A5 协议）接入 Gadgetbridge** 的完整改动、协议逆向资料和踩坑经验，供以后接入类似手环时参考。**不打算向官方提交 PR，也不需要跟进上游。**

## 仓库结构

基线上游：Codeberg `Freeyourgadget/Gadgetbridge` `bd56cf310`（2026-11-24，versionName 2026.11.1）。

| 分支 / 标签 | 内容 |
|---|---|
| **`lifesense-band5`（默认）** | 以 `bd56cf310` 为父提交的单次提交，包含最终代码（v285）+ `docs/` + `patches/`。看代码/抄结构从这里看。 |
| `master` | 上游 Codeberg 镜像（2026-12-19，2026.12.0/258），仅供对照或未来从新版开分支。 |
| `archive/v257-v285-raw` | VM 上开发过程的原始 40 个 commit（含版本递增与调试中间态），仅作历史查证，不要在其上开发。 |
| tag `v285` | 对应 `lifesense-band5` 的源码快照；Release 附件带 `Gadgetbridge-LSBand5-A5-v2026.11.29-285-debug.apk`。 |

补丁（相对 `bd56cf310`）：`patches/lifesense-band5-v285.patch`。
以后若要把本改动移植到新版上游：

```bash
git checkout -b feature/lifesense-band5 upstream/master   # upstream = codeberg URL
git apply -3 patches/lifesense-band5-v285.patch
# 冲突预期仅在：GBDaoGenerator(schema)、DeviceType、两个 strings.xml
```

注意：上游已把 Schema 推进到 165（并已有自己的 `GadgetbridgeUpdate_164`），移植时本项目补丁里的 Schema 164 / `GadgetbridgeUpdate_164.java` 要**重新编号为当时最新版本 +1**。

## 版本与改动地图

v285 版本号：`versionName 2026.11.29` / `versionCode 285`（已包含在 `lifesense-band5` 分支的 `app/build.gradle.kts` 中；后续在 GitHub 上出包请继续使用自定义且 ≥286 的 versionCode，避免覆盖安装失败）。

| 文件 | 作用 |
|---|---|
| `devices/lifesense/LSBand5Constants.java` | GATT UUID：A500 服务、A501 indicate、A502 write、A503 notify |
| `devices/lifesense/LSBand5Coordinator.java` | 设备识别/配对/能力/设置界面/偏好项声明 |
| `devices/lifesense/LSBand5SampleProvider.java` | `LSBand5ActivitySample` 数据访问（按天/时间窗查询） |
| `service/devices/lifesense/LSBand5Support.java` | **核心驱动**：A5 握手/分帧/AA01/CRC32、0x50–0x57 收发与 ACK、实时差分、睡眠门控、0x57 对账、积压摊开、落库 |
| `model/DeviceType.java`、`devices/generic_hr/GenericHeartRateCoordinator.kt` | 设备注册锚点（LS_BAND_5）与 HR 基类 open 化 |
| `GBDaoGenerator/.../GBDaoGenerator.java`、`database/schema/GadgetbridgeUpdate_164.java` | 新表 `LSBand5ActivitySample`（Schema 164）及 `rawIntensity` 补列迁移 |
| `util/healthconnect/HealthConnectUtils.kt`、`HealthConnectPermissionManager.kt`、`syncers/SpeedSyncer.kt` | Health Connect 接入与速度记录（分钟桶） |
| `activities/charts/StepAnalysis.java` | 活动分类：会话平均步频 → RUNNING/WALKING/ACTIVITY |
| `activities/charts/sleep/SleepStagesChartData.kt` | 睡眠分期图跨缺口（>30 分钟）断开 |
| `activities/SettingsActivity.java`、`ChartsPreferencesActivity.java`、`res/xml/charts_preferences.xml`、`res/values*/strings.xml` | 睡眠判定窗口、步频阈值等设置项与文案 |
| `activities/debug/MainDebugFragment.kt`、`Logging.java` | 调试输出与日志目录回退（本机环境辅助改动） |
| `app/src/test/.../BluetoothNameTest.java` | 名称映射测试 |

## 协议与数据流要点

- 手环使用私有 **A5 推送模型**，**不存在历史拉取命令**（A6 worker 的 `getStatisData` 等只属于 A6 系设备，LS Band 5 没有 A6xx GATT 服务）。不要再去逆向 A6。
- `0x51`：实时活动推送（约 20 秒），字段是**当日累计**步数/热量/距离，App 侧做差分落库。
- `0x52`：每 5 分钟睡眠体动值（0–99）；**不是心率**。按数值分档（<20 深睡、20–50 浅睡、50–70 清醒、>70 活动）；睡眠确认：默认夜间 22:00–08:00 需 6 连 ≤50，窗外需 8 连；确认后的会话不被时段门控切断。
- `0x57`：整点小时快照（也是当日累计）；用于断连缺口对账（`owed = 快照差 − 窗口内已存和`，只补不扣）。
- 断连重连：捕获上一会话最后累计位置，把首包 delta 摊到断连窗口；**窗口跨整点不摊开**，留给 0x57 对账（否则均匀摊开 + 只补不扣会造成净多计）。
- 窗口统计统一用**半开区间 `(winStart, winEnd]`**，样本查询起点 `+1`，否则边界样本会被重复计入已存和，吞掉积压步数（v285 修复）。
- 手环单连接外设；两台手机同时连会互相踢掉。Doze 会冻结后台导致夜间断链——需要系统层后台豁免（ColorOS 关闭电池限制/锁卡片），App 侧无法根治。

## 文档索引（`docs/lifesense-band5/`）

- `Lifesense_A5协议提取报告.md` — 官方 APK 反编译得到的命令/帧/字段/CRC 规格
- `乐心LS_BAND5逆向与实现总结.md` — 驱动实现结构与设计取舍
- `LS_BAND_5_项目经验总结与Fork准备.md` — 版本演进与踩坑实录（§8 的初始 fork 计划已被本 README 取代）

## 已知局限

- 睡眠体动值在断链期间无历史可补（夜间断连会丢睡眠段）。
- 白天“醒着没动”不落样本，24h 图表现为空白（与上游 GB 行为不同，属于协议/设计取舍）。
- 睡眠阀值/时段门控和步频分类均为启发式，马桶久坐等场景仍有误判可能。
- Health Connect 同步为分钟桶（步数/热量/距离/速度），睡眠无体动值。
- `StepAnalysis` 的 ACTIVITY 是所有有步数会话的兜底分类；卡路里始终由乐心固件计算，不受分类影响。
