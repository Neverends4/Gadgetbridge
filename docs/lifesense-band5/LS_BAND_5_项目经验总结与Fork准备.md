# LS Band 5 × Gadgetbridge × FakeMeter 项目经验总结与 Fork 准备

_更新：2026-12-12（v283 交付后）_

---

## 1. 项目概览

将乐心 LS Band 5 手环接入 Gadgetbridge（GB），实现步数/睡眠/心率/热量/距离/速度的采集落库，
并通过 Health Connect（HC）供 FakeMeter 项目读取。

**角色分工**

- GB：BLE 驱动 + 分钟级样本库 + HC 写入方
- FakeMeter：HC 读取方（分钟桶、确定性 clientRecordId，接口契约见《乐心LS_BAND5逆向与实现总结》）

**关键路径**

| 内容 | 路径 |
|---|---|
| 权威源码（本地） | `E:\WiiUmod\Wii_fit_U_Chinese\FitMeter\repo_reference\gadgetbridge\` |
| 构建机（VM） | `avin@192.168.66.4:~/gadgetbridge-ls/`（git 仓库，38 commits，JDK21+SDK37） |
| 交付目录 | `\\192.168.66.66\Storage\Transfer\`（APK + 日志）与工作区 `lifesense_patch\` |
| 反编译官方 SDK | `lifesense_patch\lifesense_src\`（jadx，A5/A6 协议全量） |
| 官方 APK | `\\...\Transfer\Lifesense_4.10.1.apk` |
| 构建命令 | VM 上 `cd ~/gadgetbridge-ls && ./gradlew assembleDebug` |
| 版本验证 | `aapt2 dump badging`（VM build-tools） |

**当前版本**：v283（versionName 2026.11.27 / versionCode 283），构建产物
`Gadgetbridge-LSBand5-A5-v2026.11.27-283-debug.apk`。

---

## 2. 版本历史（v257 → v283）

| 版本 | 内容 |
|---|---|
| 257→258 | 官方快照基线，改 versionName/Code 便于覆盖安装 |
| 261 | LS_BAND_5 设备注册、GenericHeartRateCoordinator 改 open、A5 握手（CRC32 多项式 0xEDB88320 / init 0 / 无终 xor） |
| 262–263 | AA01 commandVersion、时区码 0x50（UTC+8 的 15 分钟编码） |
| 264 | **关键修复**：sendAuthResponse 不能用 performInitialized()（CheckInitializedAction 会取消写入），改 createTransactionBuilder() |
| 265 | 开启 A503 notify |
| 266–267 | 0x50 用户信息 28 字节响应；官方分帧规则（>16 字节：帧1=serial(2)+totalLen(1)+seq(1)+data16，后续帧 seq(1)+data19） |
| 268–269 | 0x51/0x57 解析落库（LSBand5ActivitySample 表 + SampleProvider）；0x57 是日累计不是小时增量 |
| 270–272 | 电量=payload[5]；0x52 末字节**不是心率**（传感器未开）是睡眠体动值；接 GB.signalActivityDataFinish() |
| 273–275 | 睡眠阈值分类（<20 深 / 20-50 浅 / 50-70 清醒 / >70 活动）+ 确认窗口（缓冲低值防白天误判） |
| 276–277 | 0x57 差分落库（防双计）+ GB 用户档案接线（体重/身高/周目标，官方钳位） |
| 278 | **rawIntensity 列缺失修复** + 图表强度 /60f 归一化 + 电量历史一次性清理 |
| 279 | Schema 163→164 + GadgetbridgeUpdate_164；睡眠收紧（6 连 ≤50）；0x57 对账补差额，基线持久化 |
| 280 | SpeedSyncer（HC SpeedRecord，分钟桶距离→m/s） |
| 281 | 分类步频化（RUN>120spm / WALK≥50spm）、图表跨间隙 >30min 断开、重连积压摊开 |
| 282 | **睡眠判定时段门控**（22:00–08:00 内 6 连确认，窗外 8 连/40 分钟，设备级 prefs） |
| 283 | **积压摊开跨整点守卫**（跨小时窗口跳过摊开留给对账，修复 +133 双计） |

---

## 3. 协议知识精要（详见《Lifesense_A5协议提取报告.md》30 节）

- **GATT**：A500 服务 / A501 indicate / A502 write(0x22) / A503 notify。
  A700=Apollo DFU 升级服务；fc0a=ANCS 系；3a02/e00034bc 身份未知（不在乐心 SDK）。
- **帧格式**：packetSerial(2) + totalLen(1) + frameSeq(1) + AA01 + command + CRC32。
- **命令面**：
  - 0x50 用户信息请求（28 字节响应，含体重/身高/目标）
  - 0x51 实时推送（20 秒粒度，**日累计** steps/kcal/dist）
  - 0x52 睡眠体动值（5 分钟；payload[5]=电量，末字节=体动值 0–99）
  - 0x57 小时快照（也是日累计；重连时 burst 补推数天历史）
  - ack = 0x08 帧；无主动拉取命令（A5 下发命令全集=ProtocolCommand 字节 1–83，全是配置）
- **计数器行为**：日累计，午夜归零；归零后首条推送触发重新基线（该时刻前的步数丢失，属协议限制）。
- **粒度上限**：A5 通道历史 = 小时快照。**没有分钟级历史接口**（已侦察定案，见 §7）。

---

## 4. 实现架构要点（GB 侧）

- 新文件：`service/devices/lifesense/LSBand5Support.java`（核心驱动 ~1400 行）、
  `devices/lifesense/{LSBand5Coordinator, LSBand5Constants, LSBand5SampleProvider}`、
  `GadgetbridgeUpdate_164`。
- 三条独立入库通路，靠"减已存和"互斥：
  1. 0x51 实时差分（20s 粒度，零增量跳过 → 静止时段无样本）
  2. 0x57 小时对账（快照差 − 小时已存和 = 差额，分钟摊开、余数守恒、只补不扣）
  3. 重连积压摊开（≤2h 且**不跨整点**（v283），均摊断连窗口）
- 睡眠：0x52 体动值确认窗口机制（v282 加时段门控：22:00–08:00 内 6 连/30min，窗外 8 连/40min，
  设备级 prefs `lifesense_sleep_gate_*` / `lifesense_sleep_day_confirm_samples`）。
- 分类：StepAnalysis 按**会话平均步频**（RUN>120 / WALK≥50 / 其余 ACTIVITY；EXERCISE 需 HR，日常死代码）。
  判定只影响图表标签，不影响 HC 数值。
- HC 写入：Steps/ActiveCalories/Distance/Speed 四个 syncer **不按 kind 过滤**，样本值是多少写多少；
  SleepSyncer 写 SleepSessionRecord；延迟 = 10s 防抖 + Worker ≈ 30–55s。

---

## 5. 踩坑实录（教训浓缩）

1. **performInitialized 陷阱**：握手期写入必须用 createTransactionBuilder()，
   performInitialized 里的 CheckInitializedAction 会取消未完成初始化的写入。表现为握手卡死。
2. **DAO 建表抄漏一列**：LSBand5ActivitySample 建表时漏了 rawIntensity，基类 setRawIntensity 是空操作，
   图表恒平线。教训：新表务必对照父类字段全量核对；Schema 升级要配 GadgetbridgeUpdate_N。
3. **0x52 末字节不是心率**：曾误当心率写入，绿光都没亮（传感器未开）。**每个字段都要 ground truth 验证**，
   不能凭字段位置猜。
4. **历史污染要一次性清理**：误解析写入的电量样本会永久污染图表，靠设备级 pref 守卫的一次性清理
   （cutoff 时间戳）解决。同类错误（睡眠误判、本次 +133 步）同样处理套路。
5. **累计计数器 + 差分重建是踩坑区**：
   - 会话首条推送只立基线不落库（基线吸收误差 <22 步，可接受）；
   - 午夜归零：负 delta → 重新基线，归零前的数据协议层就丢了，App 无能为力；
   - **均匀摊开跨整点必错**（v283 教训）：断连窗口跨小时边界 + 真实计数分布不均 → 摊开在一个档多、
     一个档少，而对账"只补不扣"→ 盈余固化成净双计（实测 +133）。**修复原则：跨整点窗口一律留给对账**。
6. **删设备重配对 = 丢样本**：新 deviceId 导致历史样本查不到。告诫用户少删设备。
7. **图表数据流三层**：样本 kind（颜色/语义）→ rawIntensity（高度，需 normalizeIntensity 归一）→
   daySpec 绘制（间隙断开等）。改任何一层都可能被另一层的默认行为吞掉。
8. **官方 App 不发历史拉取命令**：见 §7——别再试图从 A5 拉分钟历史。

---

## 6. 方法论沉淀（可复用的调试套路）

- **账目重建/勾稽**：从日志提取所有推送（累计值）+ 所有落库事件，逐小时对 GB 总量 vs 手环屏幕。
  本次 +133 就是这么定位的：GB 3411 = 手环 3278 + 133，133 恰好等于一笔 fill。
- **Ground truth 三源对照**：手环屏幕显示（权威）↔ GB 日志的累计推送（0x51 totalSteps）↔ GB 库内样本和。
  三者一致的时点就是"无误差锚点"（如 20:22:53 的 3278）。
- **日志驱动**：关键路径全用 LOG.warn 留痕（握手/落库/摊开/对账/确认），事后从纯文本日志就能完整重建
  时间线。日志按天轮转时注意跨轮转的事件（午夜重置线索就藏在被轮转掉的部分）。
- **先讨论后动手**：每个调参/修复先摆数据再定方案，方案带可配置项（prefs）而非硬编码阈值。
- **VM 构建流水**：本地改 → scp 到 VM → git commit（版本快照）→ gradle → aapt2 验证 → 交付 NAS。

---

## 7. 已知局限与遗留项

| 项 | 状态 | 说明 |
|---|---|---|
| 12-12 多计的 133 步 | 遗留 | 已落库+已同步 HC，对账不扣账；可做一次性定向清理（未拍板） |
| 白天"醒着没动"无表示 | 设计现状 | 0x51 零增量跳过 + 0x52 白天值 >50 → 无样本 → 图表空白。GB 无此分类（WORN 只是主页 widget 兜底桶）；如需显示要落 AWAKE 样本并连带改覆盖判定 |
| 马桶误判残留 | 观察中 | v282 后：白天 8 连/40 分钟挡午饭久坐；但 50 分钟马桶时段仍会判睡眠。备选：day_confirm 调 11（55min）或收窄门控窗 |
| A6 通道 | 死路（已侦察定案） | LS Band 5 无 A6xx 服务；官方 App 见 A500 即判 ProtocolType.A5；A5 命令全集无历史读取。**分钟级原始数据唯一剩余路径 = 乐心云 API（网络逆向）** |
| 第三方 ROM 蓝牙栈 | 已规避 | crdroid 重连卡死，换一加官方 ROM 解决 |

---

## 8. Fork 官方 GB 到 GitHub 的准备清单（**仅方向性留档，未执行**）

### 8.1 现状资产盘点

- **上游**：Freeyourgadget/Gadgetbridge（GPLv3）。基线 ≈ 官方 2026.11.1（versionCode 257）快照。
- **E: 本地树**：权威源码，**无 .git**。
- **VM ~/gadgetbridge-ls**：git 仓库，38 commits（首个 commit = v258 时代快照，后续为版本演进），
  **这是现成的 fork 历史种子**。
- **LS_BAND_5.patch**：只覆盖 5 个 upstream 文件的修改（GenericHeartRateCoordinator.kt /
  DeviceType.java / strings.xml / strings_zh.xml / BluetoothNameTest.java），**已过时**——
  后续还改了 StepAnalysis.java、SleepStagesChartData.kt、charts_preferences、GBDaoGenerator、
  Schema、build.gradle.kts 等，fork 前需用 VM git diff 重新清点。
- **新增文件**：`service/devices/lifesense/`（LSBand5Support）、`devices/lifesense/`（Coordinator/
  Constants/SampleProvider）、GadgetbridgeUpdate_164 等——新文件对 rebase 无威胁，**改动 upstream
  文件的面才是 rebase 成本**，应尽量收敛。

### 8.2 建议执行顺序（未来某天做）

1. **导出历史**：VM 上 `git bundle create` 或直接把 ~/gadgetbridge-ls 推到 GitHub 私有仓，
   即获得带 38 commit 演进史的完整 fork 种子。
2. **对齐上游**：在 GitHub 上 fork Freeyourgadget/Gadgetbridge，把 VM 历史作为 feature 分支
   （如 `feature/lifesense-band5`）rebase 到当时的 upstream main 上，解决冲突。
3. **收敛 patch 面**：upstream 文件改动逐个审查——能挪进 lifesense 包/子类化的就挪，
   让 upstream diff 只剩 DeviceType 注册、Schema、必要的 open 修饰符这类"锚点级"修改。
4. **版本策略**：fork 后 versionCode 会与 upstream 冲突，改为自有 scheme（如日期+序号）；
   applicationId/debug suffix 决定能否与官方版共存安装。
5. **合规**：GPLv3 保留原 license 与版权声明，README 注明修改内容与构建差异。
6. **CI**：GitHub Actions 跑 `./gradlew assembleDebug`，产物挂 release。
7. **可选终局**：把 lifesense 驱动整理成 upstream PR——GB 接受新设备驱动，合入后即免除长期
   rebase 负担（需要按上游代码风格清理）。

### 8.3 风险提示

- 上游 GB 迭代快（图表框架/HC 包都在动），拖延越久 rebase 冲突越大；建议 fork 决策一旦落地尽快
  做一次对齐。
- VM 是唯一有 git 历史的副本——**先备份再动**（bundle 导出双份）。

---

## 9. 相关文档索引

| 文档 | 内容 |
|---|---|
| `Lifesense_A5协议提取报告.md` | 协议全量细节（30 节，随版本持续更新） |
| `LS_BAND_5_说明与抓包指南.md` | 使用说明与抓包方法 |
| `乐心LS_BAND5逆向与实现总结.md` | 逆向过程 + FakeMeter 对接契约（14 问） |
| `抓包进展_2026-11-25.md` | 早期抓包记录 |
| 工作日志 | `.workbuddy/memory/2026-12-09.md`（263→283 全部决策与验证） |
