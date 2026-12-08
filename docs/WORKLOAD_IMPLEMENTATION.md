# WORKLOAD_IMPLEMENTATION.md

## 1. 目标

在 `D:\patient_card-main`（SmartCare 科室概览/患者卡系统）中实现「医疗组工作量统计」，嵌入宿主 iframe，按 `deptCode` 聚合收治/转出/出院与四类有创操作医嘱数。

## 2. 修改文件

### 后端（Spring Boot 2.5.6 / Java 15，未升级版本）

| 文件 | 说明 |
|---|---|
| `backend/src/main/java/.../model/workload/WorkloadCounts.java` | 七项计数 DTO |
| `backend/src/main/java/.../model/workload/MedicalGroupWorkloadRow.java` | 分组行 |
| `backend/src/main/java/.../model/workload/MedicalGroupWorkloadResponse.java` | 响应体 |
| `backend/src/main/java/.../service/WorkloadService.java` | 聚合统计、医嘱分类、排序 |
| `backend/src/main/java/.../controller/WorkloadController.java` | `GET /api/workload/medical-groups` |
| `backend/src/test/java/.../service/WorkloadServiceTest.java` | 分类/排序/时间解析单测 |
| `backend/config/application.yml` | 本地联调双库配置（127.0.0.1:27017） |
| `backend/src/main/resources/static/overview.html` | 「医疗组工作量」入口与面板 |
| `backend/src/main/resources/static/overview.js` | 切换科室时同步 `workloadPanel.setDeptCode` |
| `backend/src/main/resources/static/overview.css` | 工作量面板样式（主色 `#5392FF`） |
| `backend/src/main/resources/static/workload-overview.js` | 面板加载/周期切换/排序/刷新 |

复用已有 `SmartCareMongoConfig`：主库 `mongoTemplate`（SmartCare）、第二库 `centerMongoTemplate`（DataCenter）。

### 前端（Angular 13，按仓库现状，未升级到 20）

| 文件 | 说明 |
|---|---|
| `frontend/src/app/workload/workload.service.ts` | HTTP 客户端 |
| `frontend/src/app/workload/workload.component.ts` | postMessage 握手、防抖请求、周期与排序 |
| `frontend/src/app/workload/workload.component.html` | 卡片 + 表格 + 状态 |
| `frontend/src/app/workload/workload.component.css` | UI 样式 |
| `frontend/src/app/app.module.ts` | 声明组件 |
| `frontend/src/app/app-routing.module.ts` | `/workload` 路由 |
| `frontend/src/app/app.component.html` | `<router-outlet>` |
| `frontend/angular.json` | 组件样式预算放宽至 8kb/16kb |

### 文档

- `docs/WORKLOAD_DATABASE_ANALYSIS.md`
- `docs/WORKLOAD_BUSINESS_RULES.md`
- `docs/WORKLOAD_IMPLEMENTATION.md`（本文）
- `docs/WORKLOAD_TEST_REPORT.md`

## 3. 新增接口

```http
GET /api/workload/medical-groups?deptCode={code}&startTime={ISO或yyyy-MM-dd HH:mm:ss}&endTime=...
```

- 时区 `Asia/Shanghai`，左闭右开
- 响应含 `summary`、`groups[]`、`qualityNotes`、`pendingNotes`、`operationMetric=executed_order_count`
- 参数非法 → 400；运行失败 → 500（日志不含 Token/完整患者隐私）

## 4. 数据源与集合

| 库 | 集合 | 用途 |
|---|---|---|
| SmartCare | `patient` | 收治/转出/出院、医疗组、hisPid |
| DataCenter | `VI_ICU_ZYYZ` | 四类有创操作已执行医嘱 |
| SmartCare | `patientCardGroupMappings` | 可选组名显示映射（展示层） |

关联键：`patient.hisPid` = `VI_ICU_ZYYZ.pid`（已用真实数据验证；`mrn` 不可用于 ZYYZ.pid）。

## 5. 统计口径摘要

详见 `WORKLOAD_BUSINESS_RULES.md`。

- **收治**：`icuAdmissionTime` ∈ 窗口，`status` 非 invalid，按 patient 文档（一次住院）计数
- **转出**：`status=discharged` 且 `dischargedType` 含「转」，离科时间 ∈ 窗口（`transferRecord` 集合为空，不可用）
- **出院**：`status=discharged` 且 `dischargedType` 不含「转」（含死亡/医嘱离院等），离科时间 ∈ 窗口
- **四类操作**：名称规则 + `status=已执行` + `orderTime` 窗口 + hisPid 归属本科室；**医嘱数量**非实际执行次数
- **医疗组**：`medicalGroup` 空 → `未分组`；排序 一组→二组→…→其他→未分组（非 `localeCompare('zh')`）

## 6. 有创操作与医疗组关联

1. 取本科室非 invalid 患者的 `hisPid → medicalGroup` 映射  
2. 按批次 `pid IN (...)` 查 ZYYZ 已执行医嘱  
3. 无法匹配本科室患者的医嘱 **不计入**（不伪造未分组）  
4. 无历史医疗组字段；操作归属使用患者当前文档 `medicalGroup`（住院中改组会有归属误差，已在规则文档说明）

## 7. 无法归属 / 待确认

- 气切耗材类（套管套件、经皮扩张套件等）→ `pendingNotes`，不进正式列
- 加收项、细胞学检查、护理/药品辅助医嘱 → 排除

## 8. 编译与测试

- 后端：`mvn -DskipTests package` 通过；`mvn -Dtest=WorkloadServiceTest test` 通过；全量 `mvn test` 通过
- 前端：`npm run build` 通过（`dist/patient-card-frontend`）
- 接口联调见 `WORKLOAD_TEST_REPORT.md`

## 9. 索引建议（需 DBA 评估后执行，本次未改库）

已有可复用：

- `patient`: `idx_patient_dept_status_admit(deptCode,status,icuAdmissionTime)`、`deptCode+admissionTime`
- `ZYYZ`: `pid+orderTime`、`orderTime`

可选增强（未创建）：

- `patient(deptCode, status, icuDischargeTime)`
- `ZYYZ(status, orderTime)` — 仍无法索引 `orderName` 正则，靠 pid 过滤后内存分类

## 10. 部署与验证

```bash
# 后端
cd backend
mvn -DskipTests clean package
# 将医院 config/application.yml 放到 JAR 同级 config/
java -jar target/patient-card-0.0.10.jar --spring.config.additional-location=file:$PWD/config/

# 前端（可选，静态页由后端托管 overview）
cd frontend
npm install --allow-remote=all
npm run build
```

验证：

1. 浏览器打开 `http://host:18088/overview.html`  
2. 宿主 iframe 加载并回传 `SmartCare` 消息  
3. 点击「医疗组工作量」→ 选周期 → 表格与合计  
4. `GET /api/workload/medical-groups?...` 返回 `success:true`  
5. 原有 dashboard / icu-overview 接口仍 200  

Angular 独立页：`http://host:18088` 构建产物路由 `/workload`（或开发服务器 `ng serve` 后访问 `/workload`）。

## 11. 安全说明

- `deptCode` 仅作查询范围，**不是**鉴权凭证；应叠加登录态与科室数据权限（与现有 OverviewController 相同约束，联调项）
- 不写死医院/科室编码；不持久化 token；不打印完整 token
- postMessage：`SmartCareReady` 握手 + 接收 `SmartCare`；`environment.allowedMessageOrigins` 非空时校验 origin
