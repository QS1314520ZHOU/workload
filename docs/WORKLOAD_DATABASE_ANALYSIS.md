# WORKLOAD_DATABASE_ANALYSIS.md

本地 MongoDB（127.0.0.1:27017）只读审查结果。远端配置 `192.168.10.183:32121` 当前不可达，分析基于本地库。

## 1. SmartCare.patient

| 项 | 结果 |
|---|---|
| 文档数 | 29,467 |
| 医疗组字段 | `medicalGroup`（string） |
| 科室编码 | `deptCode`（string）；个别文档另有 `deptCode2` |
| 患者关联键 | `hisPid`（= DataCenter.VI_ICU_ZYYZ.pid）；`mrn` 在 ZYYZ 中无 pid 侧对应时不用 |
| 收治时间 | `icuAdmissionTime`（Date，全量非空）；`admissionTime` 为住院时间 |
| 出科/转科时间 | `icuDischargeTime`、`dischargeTime`（discharged 全量非空） |
| 死亡时间 | `deathTime`（可选） |
| 状态 | `status`: discharged 24232 / invalid 5085 / admitted 124 / wait_discharged 21 / wait_admitted 3 / 其他极少 |
| 出科方式 | `dischargedType`: 转出 18855 / 医嘱离院 2640 / 死亡 877 / 出院 817 / 其他 626 / 非医嘱离院 223 / 医嘱转院 183 / 医嘱转社区 6 / null |
| 入科类型 | `admissionType`: 入院/手术/转入 等 |
| 转出目标科 | `dischargedDepartment`、`dischargedDepartmentCode` |
| 逻辑删除 | `status=invalid`（及极少 `invaild` 拼写）应排除 |
| 重复住院 | 同一 `hisPid+deptCode` 可多条文档（多次住院）；`admitted` 无同 hisPid 多条 |
| 转科历史集合 | `transferRecord`、`patientTransfer` **均为 0 条**，不能用 |
| 床位调整 | `patBedHistories` 仅为床号变更；`outRecords` 为外出检查，非转科 |

### medicalGroup 分布（全库）

- `一组` 5213、`二组` 665、`三组` 110
- null/缺失 23238、空串 1
- 其余为医生姓名等非规范组名（按原样分组）

### 样本（脱敏）

```json
{
  "hisPid": "1215833",
  "mrn": "1516513",
  "deptCode": "2927",
  "medicalGroup": "一组",
  "status": "discharged",
  "icuAdmissionTime": "2023-08-29T04:08:00.000Z",
  "icuDischargeTime": "2023-12-28T02:36:51.654Z",
  "dischargedType": "出院",
  "dischargedDepartmentCode": "2927"
}
```

### 索引（已有）

- `deptCode`、`status+deptCode`、`deptCode+admissionTime`、`idx_patient_dept_status_admit(deptCode,status,icuAdmissionTime)`
- `hisPid`、`hisPid+deptCode`

## 2. DataCenter.VI_ICU_ZYYZ

| 项 | 结果 |
|---|---|
| 文档数 | 8,562,033 |
| 医嘱名 | `orderName`（string） |
| 医嘱类型 | `orderType`: 临时/长期 |
| 状态 | `status`: 已执行 7056611 / 已停止 1367577 / 已取消 132290 / 待审 5307 / 审核 230 / null 18 |
| 分类 | `yaoType`: 治疗/药品/检验/检查/护理/手术/停止医嘱… |
| 时间 | `orderTime`、`planTime`、`reviewTime`、`stopTime`、`cancelTime` |
| 患者键 | `pid`（= patient.hisPid）；**无 deptCode** |
| 医嘱号 | `orderID`、`groupID` |

### 索引（已有）

- `pid+orderTime`、`orderTime`、`pid`、`mrn`、`orderID`、`planTime`

### 与患者关联

- `pid` 精确等于 `patient.hisPid`；用 `mrn` 查 pid 为 0 命中。
- 无科室字段 → 必须先取本科室患者 hisPid 集合，再聚合医嘱。

### 四类操作相关医嘱名（真实分布摘要）

**深静脉穿刺（计入）**

- `深静脉穿刺置管术1.000次`（已执行约 3517）
- `深静脉穿刺置管术 1.000次`、`深静脉穿刺置管术2.000次`
- `深静脉置管术1.000次`（少量）

**不计入**：护理/换药/拔除/药品【深静脉穿刺用】/超声「股深静脉」等。

**气管插管（计入置管相关）**

- `气管插管术1.000次`、`气管插管1.000支`、`新生儿气管插管术…`、`特殊方法气管插管术…`、`吸痰式气管插管…`、`更换气管插管…`

**不计入**：护理常规/护理日、去除/拔除/拔管、禁止用绳索、`气管插管换气管切开`（归气切）、药品【补气管插管用】。

**纤支镜（计入操作类）**

- `经纤支镜肺泡灌洗诊疗术…`、`经纤支镜治疗…`、`经纤支镜粘膜活检术…`、`纤支镜检查`、`纤维支气管镜检查…`、`经纤支镜防污染采样刷检查…`

**不计入**：`增加一个肺段加收`（同次加收，避免重复）、`纤支镜细胞学检查`（病理检验）、药品【纤支镜用】。

**气管切开（计入手术/操作）**

- `气管切开术1.000次`、`暂时性气管切开术`、`气管插管换气管切开1.000次`、`气管切开费1.000次`

**不计入**：护理、套管/导管更换、备包、药品【气管切开后使用】。  
**待确认**：`气管切开套管/经皮扩张气管切开管套件`（耗材+操作边界）、`经皮扩张气管切开管套件`。

### 状态口径

仅 `status=已执行` 计入；已取消/待审/已停止（长期停嘱）不计入。  
本集合无独立「实际执行记录」，故指标标记为 **医嘱数量（已执行）**，不得称实际操作次数。

## 3. DataCenter.VI_ICU_ZYBR（参考）

- 25,265 条；`pid`/`mrn`/`deptCode`/`admitTime`/`dischargeTime`/`zyzt`
- 可用于交叉验证住院，但本功能收治/转科/出院以 SmartCare.patient 为准。

## 4. 字段映射结论

| 业务 | 字段 | 说明 |
|---|---|---|
| 医疗组 | patient.medicalGroup | 空→未分组 |
| 收治 | icuAdmissionTime + deptCode + status∉invalid | 左闭右开 |
| 转出本科 | status=discharged 且 dischargedType 含「转」+ icuDischargeTime | transferRecord 空，无独立转科史 |
| 出院 | status=discharged 且 dischargedType 不含「转」+ icuDischargeTime | 含死亡/医嘱离院等 |
| 有创操作 | ZYYZ.orderName 规则 + status=已执行 + orderTime | 关联 pid=hisPid |
| 科室过滤 | patient.deptCode | ZYYZ 无科室 |

## 5. 数据限制

1. 无有效转科历史集合；转科只能用出院方式字段推断，医疗组间调整若未写「转出」则不可见。
2. `dischargedType=转出` 且 `dischargedDepartmentCode=deptCode` 约 3239 条，可能为科内转床/数据未改目标科，已在业务规则中说明。
3. ZYYZ 无执行明细，只能统计已执行医嘱数。
4. 同一患者多次住院靠多文档区分；统计按文档（一次住院记录）计数。
5. 医疗组字段大量为 null 或医生名，需未分组兜底。
