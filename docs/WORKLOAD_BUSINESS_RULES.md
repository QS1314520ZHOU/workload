# WORKLOAD_BUSINESS_RULES.md

基于 `WORKLOAD_DATABASE_ANALYSIS.md` 真实字段确认的统计口径。实现与接口均遵循本文。

## 1. 时间范围

- 时区：`Asia/Shanghai`
- 区间：左闭右开 `startTime <= eventTime < endTime`
- 前后端统一解析 ISO/`yyyy-MM-dd HH:mm:ss`；默认本月由前端计算后传参。

## 2. 医疗组

- 字段：`SmartCare.patient.medicalGroup`
- 空/`null`/空白 → `未分组`（不丢弃患者）
- 无独立 groupCode；`groupCode` 在响应中与 `groupName` 相同（或空，仅作扩展位）
- 排序：一组、二组、三组…（中文数字序）→ 其他名称按出现顺序/字典 → `未分组` 最后  
  **禁止** `localeCompare('zh')` 作为唯一规则；实现为自定义权重排序。
- 可选显示名映射复用 `DepartmentGroupMappingService`（仅展示，不改统计键）。

## 3. 收治病人数

- 来源：`patient` 集合
- 条件：
  - `deptCode` = 请求科室
  - `status` ∉ {`invalid`,`invaild`}（`admitted`/`discharged`/`wait_*` 均可有收治事件）
  - `icuAdmissionTime` ∈ [startTime, endTime)
- 去重：一条 patient 文档 = 一次 ICU 住院记录；同 hisPid 多次住院多文档分别计 1；不按姓名合并。
- 指标键：`admissionCount`

## 4. 转科病人数（本科转出）

- 来源：`patient`（`transferRecord` 为空，不可用）
- 条件：
  - `deptCode` = 请求科室
  - `status` = `discharged`
  - `dischargedType` 包含 `转`（转出 / 医嘱转院 / 医嘱转社区）
  - 离科时间 `icuDischargeTime`（缺失则 `dischargeTime`）∈ [startTime, endTime)
- **不**把 `outRecords`（外出检查）、`patBedHistories`（床号变更）当作转科。
- 医疗组间调整若未落 `dischargedType=转*`，本口径统计不到——属数据限制，已在分析文档标明。
- `dischargedDepartmentCode == deptCode` 的「转出」仍计入（出院方式为转出即结束本 ICU 住院记录）；若院内要求仅统计目标科不同，需业务确认后收紧条件。
- 指标键：`transferCount`

## 5. 出院病人数

- 条件：
  - `deptCode` = 请求科室
  - `status` = `discharged`
  - `dischargedType` **不**包含 `转`（即 出院/医嘱离院/死亡/其他/非医嘱离院/null 等）
  - 离科时间 ∈ [startTime, endTime)
- 转科 ≠ 出院；`医嘱转院`/`医嘱转社区` 计入转科，不计入出院。
- **死亡**：`dischargedType=死亡` 计入出院人数（完成离科流程的终末状态）；如需单列死亡，后续加 `deathCount` 扩展，不与转科混淆。
- `wait_discharged` 未完成出院流程 → 不计。
- 同一住院文档只计一次。
- 指标键：`dischargeCount`

## 6. 操作与 CRRT（最终口径）

数据来源：`DataCenter.VI_ICU_ZYYZ`，仅 `status=已执行`，`orderTime` 左闭右开。

| 指标 | 字段 | 单位 | 规则 |
|---|---|---|---|
| 深静脉穿刺 | `deepVenousPunctureCount` | 操作次数 | 医嘱名含 `深静脉穿刺置管术`（排除护理/药品/超声），`orderID` 去重 |
| 气管插管 | `intubationCount` | 操作次数 | 置管术式：`气管插管术`/`新生儿气管插管术`/`特殊方法气管插管术`/`气管插管N支`/`吸痰式气管插管`；排除护理、拔除/去除 |
| 纤支镜 | `bronchoscopyCount` | 操作次数 | `经纤支镜*`（排除加收/细胞学）+ `支气管镜治疗费`/`支气管肺泡灌洗费`/`支气管镜检查费`/`纤维支气管镜检查`；**同患者同日本地日期合并为 1 次**，避免两费重复 |
| 气管切开 | `tracheotomyCount` | 操作次数 | `气管切开术`/`气管切开费`/`暂时性气管切开`/`气管插管换气管切开`；排除护理、更换、套件耗材 |
| CRRT | `crrtPatientCount` | **患者人数** | 医嘱名含 `连续性肾脏替代治疗费`；按 `hisPid` 周期去重；**禁止用医嘱条数当人数** |

不统计：IABP、其他未列出操作。

### 6.1 CRRT 医疗组归属

1. 同一患者同一周期只计 1 人，且只进一个医疗组。
2. 该患者在本科室仅一个非空 `medicalGroup` → 计入该组。
3. 无有效组 → `未分组`。
4. 存在多个不同组、无法判定治疗当时归属 → `未归属医疗组`，并在 `qualityNotes` 提示。
5. 全科室 `summary.crrtPatientCount` = 各组（含未分组/未归属）之和。

### 6.2 关联

`patient.hisPid` = `ZYYZ.pid`；无法关联本科室患者的医嘱不计入。

## 7. 无法归属 / 待确认

- 医嘱无法匹配本科室患者 hisPid → 不计入任何医疗组（不伪造未分组）。
- 名称规则未覆盖但疑似操作 → 计入响应 `pendingNotes` 摘要，不进 groups/summary 正式列。
- 不得用患者姓名、床号跨库关联。

## 8. 汇总与前端

- `summary` 由后端对完整 `groups` 求和或独立聚合得到，前端不自行发明口径。
- 合计行使用后端 `summary`；若前端对 groups 求和校验，不一致时以 `summary` 为准并提示。

## 9. 明确不做

- 不写死 deptCode
- 不把医嘱数标成实际操作数
- 不用当前医疗组反推「历史上操作时所在组」以外的伪关联（当前组为唯一可用归属键；组在住院中变更而无历史组字段时，归属误差需业务接受）
- 不修改/清理 MongoDB 数据；不擅自建索引（索引建议见实现文档，由 DBA 评估）
