# WORKLOAD_V2_FIELD_EVIDENCE.md

只读审查（本地 MongoDB 127.0.0.1:27017；远端 192.168.31.185 审查时超时）。

## 1. 患者责任医生

| 字段 | 来源 | 样本 | 业务含义 | 历史保存能力 |
|---|---|---|---|---|
| `bedDoctorId` | SmartCare.patient | `300291` | 当前管床医生 ID | **仅当前值**；文档内无变更历史 |
| `bedDoctor` | SmartCare.patient | `童瑾` | 当前管床医生姓名 | 同上 |
| `treatedDoctorId` / `bedPhysicianId` | 未出现在样本 | — | — | 不存在 |
| `patInIcuHistoryList` | patient 子文档 | 再入科时间 | 再入科历史 | **非**医生变更 |
| `diagnosisHistoryList` | patient 子文档 | time/editor/diagnosis | 诊断历史 | 与医生无关 |
| `bedRecord` | SmartCare | count=0 | — | 空 |
| `transferRecord` / `patientTransfer` | SmartCare | count=0 | — | 空 |
| `shiftRecord` | SmartCare | pid/startTime/accountId/successorId | 护理/交班班次 | 班次交接，**不是**管床医生变更；pid 为 ObjectId 非 hisPid |
| `updateDataHistory` | SmartCare | type/dataSrc/editTime | 数据变更流元数据 | **无字段级前后值**，不能还原 bedDoctorId 历史 |

**结论：FAIL — `bedDoctorId` 仅具当前责任医生语义，不具备事件时历史责任医生语义。**  
收治/转科/出院事件在无其它历史医生源时必须计入「未归属医疗组」，并输出质量说明。禁止用当前 bedDoctorId 伪造历史归属。

## 2. 操作相关医生

| 字段 | 集合 | 样本 | 含义 | 能否代表执行医生 |
|---|---|---|---|---|
| `orderDoctor` / `orderDoctorID` | DataCenter.VI_ICU_ZYYZ | 陈晓东 / 300707 | **开立医生** | **否** |
| `reviewer` / `reviewerID` | VI_ICU_ZYYZ | 张榆 / 303025 | 审核人 | 否 |
| `exeMethod` | VI_ICU_ZYYZ | 部分非空 | 执行方式码，非人员 | 否 |
| `orderExeRecord` | SmartCare | count=0 | — | 空 |
| `VI_ICU_PATOPER.doctor/doctorID` | DataCenter | 有手术医生 | 手术记录，与 ZYYZ 医嘱无可靠一一对应 | 不能默认等同于四类操作执行者 |

500 条已执行医嘱抽样：`orderDoctorID` 100% 有值，`reviewer` 约 99.6%。  
**结论：FAIL — 现有数据仅支持「开立医生归属」，不能声称「实际操作执行医生归属」。**  
统计仍用 `orderDoctorID` 做归属匹配，但质量说明与文档必须标注为开立医生。

## 3. MongoDB 事务能力

| 项 | 结果 |
|---|---|
| 部署 | standalone（`replSetGetStatus` 失败） |
| `isWritablePrimary` | true |
| 事务 | **不可用**（需 replica set / mongos） |

**结论：批量轮换不能依赖多文档事务**；必须使用操作锁 + 轮换操作日志 + 可恢复回滚。
