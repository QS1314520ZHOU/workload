# WORKLOAD_V2_BUSINESS_RULES.md

## 1. 核心原则

**按事件发生时间匹配当时责任医生，再按医生历史归属确定医疗组。**

禁止：用当前 `patient.medicalGroup` 覆盖历史；姓名/床号关联；字典序选组；用最近配置反推更早时间；随机分配。

## 2. 归属匹配顺序

1. 事件自带可信 `groupCode` 且当时有效 → 用之（当前数据源无此字段，预留）
2. 事件责任医生 `doctorId` + `deptCode` + `eventTime` → `medicalGroupAssignments`
3. 无 doctorId / 无重叠归属 → **未归属医疗组** + qualityNotes

显示名：按 `eventTime` 取 `medicalGroups.nameHistory`；`patientCardGroupMappings` 仅作旧显示名转换，不参与归属推断。

## 3. 各指标事件时间

| 指标 | eventTime | 责任医生 |
|---|---|---|
| 收治 | `icuAdmissionTime` | `bedDoctorId` |
| 转科 | `icuDischargeTime` 或 `dischargeTime` | `bedDoctorId` |
| 出院 | 同上 | `bedDoctorId` |
| 四类操作 | `orderTime` | `orderDoctorID` |
| CRRT | 该患者窗口内**首次**有效 CRRT `orderTime` | 首次事件的 `orderDoctorID` |

操作名称匹配、已执行过滤、orderID 去重、纤支镜同日合并、CRRT 按 hisPid 去重：**保持 V1 口径不变**。

## 4. 整组轮换

批量：校验医生/原归属/新归属/时间冲突 → 预览 → 锁定 → 结束旧区间 + 插入新区间 → 审计。  
独立 Mongo 无事务时：`medicalGroupOpsLocks` 互斥 + revision 乐观锁 + 失败回滚已改区间。

## 5. 质量说明（不得静默）

- 未找到责任医生 / 归属历史
- 归属区间重叠（读取时告警）
- 医疗组已停用
- 操作缺少 `orderDoctorID`
- CRRT 首次事件无法归属

## 6. 兼容

- 不删 `patientCardGroupMappings`
- 不把旧映射自动转成带生效期的人员归属
- 不改 patient / ZYYZ 原始文档
