# WORKLOAD_V2_TEST_REPORT.md

## 1. 构建

| 项 | 结果 |
|---|---|
| `mvn -DskipTests package` | 通过 |
| `mvn -Dtest=WorkloadServiceTest,MedicalGroupOrgServiceTest,DepartmentGroupMappingServiceTest test` | 通过 |
| `npm run build` | 通过 |

## 2. 单元测试覆盖

- 时间区间重叠 / 左闭右开
- 医嘱分类口径（与 V1 一致）
- CRRT 患者去重
- 医疗组排序（一组…未归属…未分组）
- 区间解析

## 3. 关键逻辑（代码审查 + 设计）

| 需求 | 实现 |
|---|---|
| 禁止字典序选组 | `resolveOperationGroup` 已删除；归属只走 `resolveGroupAt` |
| 禁止用当前 medicalGroup | 患者事件用 `bedDoctorId`+事件时间 |
| 整组轮换原子性 | 锁 + 预校验 + 失败回滚 |
| 区间冲突 | `overlaps` + `assertNoOverlap` |
| 改名保留历史 | `nameHistory` 追加 |
| CRRT 首次事件归属 | `crrtFirstByPid` |
| 操作医生 | `orderDoctorID`（开立医生；缺失→未归属） |

## 4. 联调待办（需医院环境）

1. 创建医疗组档案与历史归属后，对比 10/11 月工作量是否按当时组拆分  
2. 整组轮换预览与确认  
3. 并发保存 revision 冲突  
4. 原科室概览/患者卡回归  

## 5. 历史数据兼容

- 不迁移旧 `patientCardGroupMappings` 为带时间归属  
- 未配置归属前，工作量事件进「未归属医疗组」并写 qualityNotes  
- 不修改 patient / ZYYZ 原始文档  

## 6. 验收对照

见 `docs/WORKLOAD_V2_BUSINESS_RULES.md` 与任务书 §12；单测覆盖 9–13 项纯逻辑，集成项依赖院内库配置。
