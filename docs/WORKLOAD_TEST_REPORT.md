# WORKLOAD_TEST_REPORT.md

测试环境：本地 MongoDB `127.0.0.1:27017`（SmartCare + DataCenter）；后端 JAR `patient-card-0.0.10.jar` 端口 `18088`；JDK 15；测试日期 2026-12-08。

## 1. 编译 / 单测

| 项 | 结果 |
|---|---|
| `mvn -DskipTests package` | 通过 |
| `mvn -Dtest=WorkloadServiceTest test` | 6/6 通过 |
| `mvn test`（含既有用例） | 通过 |
| `npm run build` | 通过 |

WorkloadServiceTest 覆盖：

- 深静脉穿刺：计入置管术，排除护理/药品
- 气管插管：计入插管术/支数，排除护理/去除；换气切归气切
- 纤支镜：计入操作，排除加收/细胞学
- 气切：计入术式，套件类进 pending
- 医疗组排序：一组→二组→三组→其他→未分组
- 时间解析：`yyyy-MM-dd HH:mm:ss`

## 2. 接口联调

### 2.1 正常查询（deptCode=2927，2023-12）

```http
GET /api/workload/medical-groups?deptCode=2927&startTime=2023-12-01T00:00:00&endTime=2024-01-01T00:00:00
```

- HTTP 200，`success=true`
- `summary`: admission 56 / transfer 46 / discharge 12 / deep 15 / intubation 33 / bronchoscopy 123 / tracheotomy 10
- `groups`: 一组、二组、未分组（顺序正确，未分组最后）
- `operationMetric=executed_order_count`
- 各组之和 **等于** `summary`（七项全部一致）
- `qualityNotes` / `pendingNotes` 有输出（含气切耗材待确认）

### 2.2 不同科室

- `deptCode=3414` 同期：200，`groups` 可与 2927 不同（本期为 0 组空表，`summary` 全 0）
- `deptCode=2927` 2026-11：200，`admissionCount=29`，7 个医疗组 — 与 2023-12 结果不同，说明按科室+时间过滤有效

### 2.3 参数校验

| 请求 | 结果 |
|---|---|
| `deptCode=` 空 | 400 |
| `endTime < startTime` | 400 |

### 2.4 原有功能回归

| 接口 | 结果 |
|---|---|
| `GET /api/patients/dashboard/2927` | 200 |
| `GET /api/v1/icu-overview?deptCode=2927&windowPreset=last24h` | 200 |
| `GET /overview.html` | 200，含 `workload-overview` |
| `GET /workload-overview.js` | 200 |

## 3. postMessage / 前端（代码审查 + 静态资源）

| 项 | 状态 |
|---|---|
| 发送 `SmartCareReady` | Angular `WorkloadComponent` 与 `workload-overview.js` 均实现；overview.js 既有握手保留 |
| 接收 `SmartCare` 读 `patient.deptCode`，空则 `deptCode2` | 已实现 |
| 两者皆空 | Angular 显示「科室信息不可用」；overview 依赖既有上下文提示 |
| 禁止默认科室码 / 写死码 | 未写死任何 deptCode |
| deptCode 变化重查 | Angular：`deptCode !== this.deptCode` 才 load；overview：`switchDept` 同步 `workloadPanel` |
| 连续请求防覆盖 | Angular `requestSequence`；overview 面板 `state.sequence` |
| 组件销毁移除监听 | `ngOnDestroy` 移除 `message` |
| 不持久化 token / 不打印 token | 未存储、未 log token |
| origin 白名单 | `environment.allowedMessageOrigins` / `ALLOWED_ORIGINS` 空=联调放行，非空=校验 |
| 主色 #5392FF | Angular CSS 与 overview CSS 使用 |

说明：完整宿主 iframe 联调需医院宿主环境；本机以接口 + 静态页资源 + 单测覆盖逻辑路径。

## 4. 业务口径抽样核对

- 收治 2927/2023-12：一组 43 + 二组 10 + 未分组 3 = 56，与独立 Mongo 聚合一致
- 转出：dischargedType 含「转」+ 窗口，46
- 出院（非转）：12
- 操作：仅已执行医嘱；护理/取消不计入；加收不计入纤支镜正式数

## 5. 已知限制

1. 远端库 `192.168.10.183` 当前不可达，联调用本地库；部署时改 `config/application.yml`。
2. 无真实转科历史集合；转出依赖 `dischargedType`。
3. 操作为医嘱数，非护理执行单次数。
4. 宿主鉴权与科室数据权限为联调项，接口暂未绑定登录态。
5. Angular 路由 `/workload` 需宿主或静态托管指向构建产物；科室概览主路径为 `overview.html` 面板。

## 6. 结论

- 后端编译、单测、工作量 API、合计一致性、参数校验、既有接口回归：**通过**
- 前端 Angular 构建：**通过**
- 需院内确认：出院是否含死亡（当前含）、转出同科目标码是否计数（当前计）、气切耗材类是否计入
