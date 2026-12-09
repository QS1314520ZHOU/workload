# WORKLOAD_V2_ROUND3_ACCEPTANCE.md

基线：`927c90f` → 本轮提交见 git log。  
范围：预览一致性、rotationOps 恢复、锁续期。不改统计口径、不连正式库、不部署生产。

## 1. 预览是否在写入前生成？

**PASS** — `batchRotation()` 先 `previewFromBody()`（只读），`valid!=true` 直接拒绝；之后才 `acquireLock` / 插入 opLog / 改归属。

## 2. 提交返回的 before/after 是否与真实执行前后一致？

**PASS** — 成功响应内 `preview` 为**执行前保存的快照**，不再在成功后重查 DB。  
测试：`groupSwapPreviewMatchesBeforeAndReturnedSnapshot`（4 人整组交换，返回 preview.before/after 与提交前 preview 一致；库内 after 与 resolveGroupAt 一致）。

## 3. 是否实现 revision 乐观锁？

**PASS** —  
- 预览写入 `assignmentSnapshots`（doctorId / assignmentId / revision）  
- 提交可携带 body.assignmentSnapshots（先预览后提交）  
- 关闭旧归属：`_id + revision` 条件 update；失败 → `ConcurrentModificationException`「请重新预览」  
测试：`concurrentRevisionChangeRejectsSubmit` PASS。

## 4. 日志写入失败是否阻止继续写入？

**PASS** — `appendOpLogOrFail` / `markOpLogOrFail` 匹配 0 或异常即抛 `IllegalStateException`，不进入下一步业务写。  
opLog 状态机：`pending → applying → applied | rolled_back | failed`（恢复路径含 `recovering`）。

## 5. 进程异常后能否扫描和恢复遗留操作？

**PASS** —  
- `@PostConstruct recoverOnStartup()` 扫描 `pending|applying`  
- `recoverIncompleteRotations()`：CAS 抢占 `recovering`，按 **rotationId 查询** closed/created 记录回滚  
- 不依赖 closedIds/createdIds 数组  
测试：`recoverAfterCrashClosesAndCreatesRolledBack` PASS。

## 6. 恢复程序与正常操作竞争风险？

**部分 PASS** —  
- 恢复前检查有效锁，他方持锁则 `skipped`  
- CAS 状态防止双恢复  
- 测试：`recoverIsIdempotentAndSkipsWhenLockHeldByOther` PASS  
**残留风险（非 FAIL 项但需知悉）**：恢复与正常轮换若同时通过锁检查的瞬间窗口极短，依赖 TTL/CAS；无事务保证。

## 7. 锁是否支持续期？

**PASS** —  
- `operationId = UUID`  
- `renewLock(dept, op)` 同时匹配 `_id + operationId`  
- 轮换循环按 `renew-interval-ms` 续期；失败抛错停止写入  
- `releaseLock` 只删自己的 operationId  
- 配置：`lock-ttl-ms` / `renew-interval-ms` / `max-duration-ms`  
测试：`lockRenewRequiresMatchingOperationId` PASS；`lockRenewFailureStopsWriteViaBatch`（max-duration 中止）PASS。

## 8. 是否仍存在非事务多文档写入窗口？

**是 — 明确 FAIL（架构限制）**  
MongoDB **standalone，无多文档事务**。关闭旧归属 + 创建新归属 + opLog 为多文档写入，崩溃瞬间可能留下部分状态，需 `recoverIncompleteRotations` / `rotationOps.manualInterventionRequired`。  
**应用层日志回滚 ≠ 数据库事务原子性**（已在代码注释与恢复结果 `transactionNote` 标明）。

## 9. 所有测试是否真实执行通过？

**PASS**（本地 127.0.0.1:27017 隔离库）：

| 套件 | 结果 |
|---|---|
| `MedicalGroupOrgRound3IntegrationTest`（10 项） | **PASS** |
| `MedicalGroupOrgRotationIntegrationTest` | **PASS** |
| `WorkloadAttributionIntegrationTest` | **PASS** |
| 既有 unit tests | **PASS** |
| `mvn test` / `mvn package` | **PASS** |
| `npm run build` | **PASS** |

### Round3 测试清单

1. 整组交换 preview 一致 + 返回快照 — PASS  
2. 并发 revision 变化拒绝 — PASS  
3. 未来生效点前后分布 — PASS  
4. invalid preview 阻止提交 — PASS  
5. opLog 状态 applied / UUID — PASS  
6. 崩溃遗留恢复（按 rotationId）— PASS  
7. 恢复幂等 + 他锁跳过 — PASS  
8. 锁续期匹配 operationId — PASS  
9. max-duration 中止写入 — PASS  
10. operationId 唯一 UUID — PASS  

## 10. 关键结论摘要

| 项 | 结论 |
|---|---|
| 预览先于写入 | **PASS** |
| 返回 preview 不重查 | **PASS** |
| revision 乐观锁 | **PASS** |
| 日志失败中止 | **PASS** |
| 启动/手工恢复 | **PASS** |
| 恢复竞争 | **PASS（有锁+CAS）** |
| 锁续期 | **PASS** |
| 多文档非事务窗口 | **FAIL（standalone 限制，已文档化）** |
| 测试真实通过 | **PASS** |
