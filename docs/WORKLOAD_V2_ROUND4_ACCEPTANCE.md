# WORKLOAD_V2_ROUND4_ACCEPTANCE.md

基线：`edad9b03d9ba64909c7961e829caa66e4e6c5754`  
本轮：恢复状态机、恢复互斥、快照完整性、故障注入。  
不改统计口径、不连医院正式库、不部署生产。

## 修改文件

| 文件 | 变更 |
|---|---|
| `MedicalGroupOrgService.java` | recovering 租约/owner/重试；恢复先抢科室锁；assignmentSnapshots 全量校验；listRotationOps |
| `MedicalGroupOrgController.java` | `GET rotation-ops/{dept}`、`POST recover` |
| `MedicalGroupOrgRound4FaultInjectionTest.java` | 17 项故障注入/恢复/快照测试 |
| `docs/WORKLOAD_V2_ROUND4_ACCEPTANCE.md` | 本文 |

## 关键代码变更

1. **P0-1 recovering 状态机**  
   - 字段：`recoveryOwner` / `recoveryStartedAt` / `recoveryLeaseUntil` / `recoveryAttemptCount` / `recoveryUpdatedAt`  
   - 扫描：`pending` + `applying` + **租约过期的 recovering**  
   - CAS 认领写入 owner+租约；步骤前校验 owner  
   - 超过 `recovery-max-attempts` → `failed` + `manualInterventionRequired`  
   - 成功 → `rolled_back`；失败 → `failed` + 人工标志  

2. **P0-2 恢复科室互斥锁**  
   - 恢复先 `acquireLock(dept, UUID恢复id)`，续期/释放匹配 dept+operationId  
   - 持锁期间正常轮换拿不到锁  

3. **P0-3 assignmentSnapshots**  
   - 预览为**每位轮换医生**生成一条快照（含无归属 null 字段）  
   - 提交校验：条数/重复/缺失、assignmentId、revision、groupCode、effectiveFrom/To、存在性双向一致  
   - 失败 → `ConcurrentModificationException`「请重新预览」，不写业务  

## 测试真实执行结果

`mvn test`：**PASS**（全部）  
`mvn package`：**PASS**  
`npm run build`：**PASS**  
`MedicalGroupOrgRound4FaultInjectionTest`：**17/17 PASS**（本地隔离库 `workload_v2_round4_test`）

| # | 场景 | 结果 |
|---|---|---|
| A1 | opLog insert 注入失败 → 不写业务 | **PASS**（故障日志见下） |
| A2 | closedIds push 失败 → 回滚旧归属 | **PASS** |
| A3 | applied 状态写入失败 → 回滚 | **PASS** |
| B1 | 锁续期失败（第2次 renew）→ 停写+回滚 | **PASS** |
| B2 | 不释放他人锁 | **PASS** |
| C1 | recovering 租约过期 → 再认领完成恢复 | **PASS** |
| C2 | 未超时 recovering 不抢占 | **PASS** |
| C3 | 恢复次数达上限 → failed+manual | **PASS** |
| D1 | 恢复持锁时轮换/恢复互斥 | **PASS**（双线程） |
| E1 | 空快照拒绝 | **PASS** |
| E2 | 快照缺医生拒绝 | **PASS** |
| E3 | 重复快照 / assignmentId 错拒绝 | **PASS** |
| E4 | revision / groupCode 错拒绝 | **PASS** |
| E5 | 预览后旧归属删除拒绝 | **PASS** |
| E6 | 预览后新归属插入拒绝 | **PASS** |
| E7 | 区间篡改拒绝 | **PASS** |
| ops | listRotationOps 运维字段 | **PASS** |

第三轮既有测试（Round3/Rotation/Attribution/Unit）：**PASS**

### 故障注入日志（摘录，测试输出）

```
injected opLog insert fail → status=rolled_back error=轮换操作日志写入失败，已中止
injected closedIds push fail → status=rolled_back error=操作日志写入失败(closedIds)，中止轮换
injected applied mark fail → status=rolled_back error=操作日志状态写入失败，中止
lock renew fail → ConcurrentModificationException 锁续期失败，停止后续写入
```

## 验收对照

| # | 标准 | 结果 |
|---|---|---|
| 1 | recovering 超时可重新认领 | **PASS** |
| 2 | 恢复中再崩溃可继续恢复 | **PASS**（租约过期再认领） |
| 3 | 恢复与正常轮换互斥 | **PASS** |
| 4 | 锁续期失败停止写入 | **PASS** |
| 5 | 快照缺失不能绕过乐观锁 | **PASS** |
| 6 | assignmentId 参与校验 | **PASS** |
| 7 | 日志故障注入真实执行 | **PASS** |
| 8 | 恢复并发真实执行 | **PASS** |
| 9 | 不破坏第三轮功能 | **PASS** |
| 10 | standalone 非事务披露 | **ARCHITECTURE LIMITATION** |

## 架构限制（明确披露）

- MongoDB **standalone 无多文档事务**；恢复为应用层按 rotationId 回滚，**不等于** DB 事务原子性。  
- 崩溃瞬间仍可能留下部分写入，依赖 rotationOps 恢复/人工标志。  

## 未解决风险

1. 正常轮换与恢复之间的窗口依赖锁 TTL/CAS，极端时钟偏移下理论上仍有竞态。  
2. 自动恢复失败后依赖人工处理 `manualInterventionRequired`。  
3. 无 SSO 正式权限（沿用 edit-key）。  

## 是否允许进入隔离环境试运行？

**允许（有条件）** — 条件：  
- 仅隔离/联调环境  
- 配置 `overview.group-mapping.edit-key`  
- 监控 `rotation-ops` 中 `failed`/`manualInterventionRequired`  
- 不接医院生产患者库  

**结论：代码与故障注入测试完成，可进入隔离试运行；生产部署仍 FAIL（本轮明确不部署）。**
