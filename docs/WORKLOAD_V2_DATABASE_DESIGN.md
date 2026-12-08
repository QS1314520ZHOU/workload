# WORKLOAD_V2_DATABASE_DESIGN.md

## 1. 范围

在 SmartCare 主库新增两个集合（及审计/锁集合），不修改 `patient`、`VI_ICU_ZYYZ` 原始数据。

| 集合 | 用途 |
|---|---|
| `medicalGroups` | 医疗组组织档案与名称历史 |
| `medicalGroupAssignments` | 医生→医疗组人员归属历史 |
| `medicalGroupAuditLogs` | 变更审计 |
| `medicalGroupOpsLocks` | 独立节点下的操作互斥锁 |

## 2. medicalGroups

```json
{
  "_id": "ObjectId",
  "deptCode": "3439",
  "groupCode": "G01",
  "nameHistory": [
    { "groupName": "一组", "effectiveFrom": ISODate("2026-01-01T00:00:00+08:00"), "effectiveTo": null }
  ],
  "status": "active|disabled",
  "createdAt": ISODate,
  "updatedAt": ISODate,
  "revision": 1
}
```

约束：

- `(deptCode, groupCode)` 唯一（应用层校验 + 唯一索引建议）
- `groupCode` 与中文名解耦
- 改名追加 `nameHistory` 条目，不覆盖旧名
- `status=disabled` 仍可查询历史

### 名称在时刻 T 的取值

`effectiveFrom <= T < effectiveTo`（`effectiveTo=null` 表示至今）；无命中则用最近一条已生效历史。

## 3. medicalGroupAssignments

```json
{
  "_id": "ObjectId",
  "deptCode": "3439",
  "doctorId": "300435",
  "doctorName": "黄斌",
  "groupCode": "G01",
  "effectiveFrom": ISODate("2026-10-01T00:00:00+08:00"),
  "effectiveTo": null,
  "status": "active|ended|superseded",
  "reason": "整组轮换",
  "createdAt": ISODate,
  "updatedAt": ISODate,
  "createdBy": "admin",
  "updatedBy": "admin",
  "revision": 1
}
```

约束：

- 医生唯一键：`deptCode + doctorId`
- 同一医生同一科室时间区间不得重叠：`from < otherTo && otherFrom < to`（`to=null` 视为 +∞）
- 时间语义：`effectiveFrom <= eventTime < effectiveTo`
- `doctorId` 来源：`patient.bedDoctorId`（SmartCare 实际存在）
- `doctorName` 仅展示
- 已生效区间不可直接覆盖；纠错写新记录并记审计

## 4. 索引建议（需 DBA 评估，代码不自动建）

```
medicalGroups: { deptCode:1, groupCode:1 } unique
medicalGroupAssignments: { deptCode:1, doctorId:1, effectiveFrom:1 }
medicalGroupAssignments: { deptCode:1, groupCode:1, effectiveFrom:1 }
```

## 5. 关联字段（只读审查结论）

| 数据 | 字段 |
|---|---|
| 患者责任医生 | `patient.bedDoctorId`（如 `300435`）、展示名 `bedDoctor` |
| 医嘱开立医生 | `VI_ICU_ZYYZ.orderDoctorID` / `orderDoctor` |
| 患者住院 | `hisPid` = `ZYYZ.pid` |

说明：`orderDoctorID` 为开立医生，**不默认等于**实际执行责任医生；有开立医生时优先用于归属匹配，缺失或无归属历史 → 未归属。
