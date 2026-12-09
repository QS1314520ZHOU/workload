# WORKLOAD_V2_UPGRADE.md

## 升级步骤

1. 备份 SmartCare 库（只新增集合，不改 patient）。
2. 部署新 JAR（`backend/target/workload-2.0.0.jar`）。
3. 确认 `overview.group-mapping.edit-key` 已配置（管理写口令）。
4. 前端：`npm run build` 产物或使用后端托管静态页。
5. 打开工作量页 →「医疗组管理」：
   - 创建 groupCode（如 G01）与名称生效期  
   - 录入医生 bedDoctorId 历史归属（含过去月份）  
   - 需要时做整组轮换预览并确认  

## 验证

- 查 10 月工作量：只反映 10 月有效归属  
- 查 11 月：反映 11 月归属  
- 跨月自定义区间：按事件时间拆分  
- 未配置归属时：出现「未归属医疗组」与 qualityNotes  

## 回滚

移除新 JAR，恢复旧版；新集合可保留不影响旧逻辑（旧版不读取它们）。
