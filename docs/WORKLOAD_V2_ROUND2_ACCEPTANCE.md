# WORKLOAD_V2_ROUND2_ACCEPTANCE.md

基线提交：`4285b16`（本地工作区已修改，待提交）。

## 一、修改文件

| 文件 | 变更 |
|---|---|
| `MedicalGroupOrgService.java` | P0-1 排除当前归属再验重叠；P0-4 原子锁+operationId+rotationOps；P1-1 完整 preview |
| `WorkloadService.java` | P0-2 患者事件不再用 bedDoctorId；P0-3 标注开立医生 |
| `MedicalGroupOrgController.java` | P1-3 操作人 header + sso-pending 标记 |
| `medical-group-admin.component.*` | P1-2 整组轮换加载/移除/预览提交 |
| `docs/WORKLOAD_V2_FIELD_EVIDENCE.md` | 字段证据表 |
| `MedicalGroupOrgRotationIntegrationTest.java` | 新增集成测试 |
| `WorkloadAttributionIntegrationTest.java` | 新增归属集成测试 |
| `MedicalGroupOrgServiceTest.java` / `WorkloadServiceTest.java` | 既有单测保留 |

## 二、问题与修复

### P0-1 batchRotation 区间冲突

- **原因**：`assertNoOverlap(..., null, null)` 未排除将结束的当前归属，开放区间与自身重叠导致正常调组失败。
- **修复**：`findActiveAssignment` 取当前记录，`assertNoOverlap(..., excludeId)`；仍检查其它历史/未来区间；禁止新归属早于当前 `effectiveFrom`。
- **测试**：`currentRotationSucceedsAndClosesOldAssignment` PASS；`overlappingOtherIntervalRejected` PASS；`futureRotationKeepsSemantics` PASS；`noCurrentAssignmentStillWorks` PASS。

### P0-2 患者事件历史责任医生

- **原因**：仅用当前 `bedDoctorId` 匹配事件时间归属，字段无历史语义。
- **证据**：`docs/WORKLOAD_V2_FIELD_EVIDENCE.md` — FAIL，无事件时医生历史。
- **修复**：`resolvePatientGroup` 恒返回 `未归属医疗组`；`hasEventTimeResponsibleDoctor()==false`；qualityNotes 写明 P0-2。
- **测试**：`patientEventsWithoutHistoryGoUnassigned` PASS；`changingBedDoctorIdDoesNotChangeHistoricalAttribution` PASS。

### P0-3 操作医生字段

- **原因**：`orderDoctorID` 实为开立医生；无可靠执行医生字段；`orderExeRecord` 空。
- **结论**：**FAIL — 不能代表实际执行医生**；仅支持开立医生归属。
- **修复**：qualityNotes 增加 P0-3 声明；统计定义未改。
- **测试**：`orderDoctorIdIsOrderingDoctorQualityNote` PASS（含「开立医生」说明）。

### P0-4 批量轮换原子性

- **原因**：锁先查后 upsert 有竞态；固定 operator；unlock 删整锁；standalone **无事务**（REPLSET=no）。
- **修复**：
  - `insert` 唯一 `_id` 抢锁；过期锁条件 `update` 抢占
  - 唯一 `operationId`；`releaseLock` 只删自己的 `operationId`
  - `medicalGroupRotationOps` 落 closedIds/createdIds，失败按日志回滚
  - 关闭前保存 `prevEffectiveTo/prevStatus`
- **测试**：`lockCompetesAndDoesNotReleaseForeignLock` PASS；失败路径 rotationOps 状态 `rolled_back`（日志可见）。

### P1-1 轮换预览

- **原因**：before/after 把轮换行重复追加，after 仅名单非完整分布。
- **修复**：按生效点完整读归属 → before；after=before 应用移动；校验重复医生/未知医生/无效组/冲突/原组不一致；`valid` 标志。
- **测试**：`previewFullBeforeAfterAndDuplicateDetection` PASS（before 总数=3，重复医生检出）。

### P1-2 整组轮换 UI

- **原因**：仅手工逐条医生。
- **修复**：选择原组/目标组/生效日 → `loadGroupRotationMembers` → 可移除 → `useGroupRotationAsBatch` → 后端 preview → 确认提交。
- **测试**：后端 `wholeGroupRotationTwoGroupsSwap` PASS；前端 `ng build` PASS。

### P1-3 操作人审计

- **原因**：写死 `edit-key-operator`。
- **修复**：`X-Operator-Id` 可选 + `(untrusted-header)`；无 SSO 默认 `edit-key-operator(sso-pending)`。
- **结论**：**正式用户权限控制 FAIL（待接入 SSO）**，审计仅占位。

## 三、测试结果汇总

| 套件 | 结果 |
|---|---|
| `MedicalGroupOrgRotationIntegrationTest`（本地 Mongo 真实库） | **PASS**（12 项） |
| `WorkloadAttributionIntegrationTest`（本地 Mongo） | **PASS**（6 项） |
| `WorkloadServiceTest` / `MedicalGroupOrgServiceTest` | **PASS** |
| `mvn test` 全量 | **PASS** |
| `mvn package` | **PASS** |
| `npm run build` | **PASS** |

覆盖验收点：1–7、9–15 见集成测试；8（中途失败恢复）通过 rotationOps `rolled_back` 与回滚断言间接覆盖（invalid group 失败后原数据完整）。

## 四、关键结论（必须阅读）

| 问题 | 结论 |
|---|---|
| `bedDoctorId` 是否具备历史责任医生语义？ | **否 — FAIL**。仅当前值；收治/转科/出院一律未归属，直至接入事件时医生源。 |
| `orderDoctorID` 是否代表实际执行医生？ | **否 — FAIL**。仅为开立医生；质量说明已标注。 |
| 批量轮换是否真正原子化？ | **部分 PASS**：standalone 无事务；已用原子锁+操作日志+回滚做到「应用层全成/全败 + 可恢复」。多文档崩溃瞬间仍依赖 rotationOps 人工/脚本恢复，**非磁盘级原子**。 |
| 是否仍存在不能上线的问题？ | **是**：① 患者事件无历史医生→工作量收治/转科/出院全进未归属（业务上不可用直到补数据源）；② 无 SSO 正式权限；③ 无执行医生字段。四类操作/CRRT 仅开立医生归属可用。 |

## 五、未连正式库、未改 patient/ZYYZ、未部署生产。
