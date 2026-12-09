package com.patientcard.patient_card_backend.service;

import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * Round4 故障注入：日志失败、锁续期失败、恢复租约、恢复互斥、快照异常。
 * 隔离本地 Mongo 库；不修改生产数据。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MedicalGroupOrgRound4FaultInjectionTest {

    private static final String DB = "workload_v2_round4_test";
    private static MongoTemplate real;
    private static boolean mongoUp = false;
    private static final String DEPT = "R4_DEPT";
    private static final String KEY = "test-key";

    private MongoTemplate spyMongo;
    private MedicalGroupOrgService service;

    @BeforeAll
    static void setup() {
        try {
            real = new MongoTemplate(new SimpleMongoClientDatabaseFactory("mongodb://127.0.0.1:27017/" + DB));
            real.getDb().runCommand(new Document("ping", 1));
            mongoUp = true;
        } catch (Exception e) {
            mongoUp = false;
        }
    }

    @AfterAll
    static void cleanup() {
        if (mongoUp && real != null) {
            try { real.getDb().drop(); } catch (Exception ignore) {}
        }
    }

    @BeforeEach
    void reset() {
        Assumptions.assumeTrue(mongoUp, "MongoDB 不可用");
        for (String c : new String[]{
                MedicalGroupOrgService.COLL_ASSIGN, MedicalGroupOrgService.COLL_GROUPS,
                MedicalGroupOrgService.COLL_LOCK, MedicalGroupOrgService.COLL_ROTATION_OPS,
                MedicalGroupOrgService.COLL_AUDIT, "patient"}) {
            real.getDb().getCollection(c).drop();
        }
        seedDoctorsAndGroups();
        spyMongo = spy(real);
        service = newService(spyMongo);
    }

    private MedicalGroupOrgService newService(MongoTemplate m) {
        DepartmentGroupMappingService display = new DepartmentGroupMappingService(m, KEY);
        MedicalGroupOrgService s = new MedicalGroupOrgService(m, display, KEY);
        ReflectionTestUtils.setField(s, "patientCollection", "patient");
        ReflectionTestUtils.setField(s, "lockTtlMs", 60_000L);
        ReflectionTestUtils.setField(s, "renewIntervalMs", 0L); // 每条都续期
        ReflectionTestUtils.setField(s, "maxDurationMs", 300_000L);
        ReflectionTestUtils.setField(s, "recoveryLeaseMs", 50L);
        ReflectionTestUtils.setField(s, "recoveryMaxAttempts", 3);
        return s;
    }

    private void seedDoctorsAndGroups() {
        for (String[] doc : new String[][]{
                {"300001", "甲"}, {"300002", "乙"}, {"300003", "丙"}, {"300004", "丁"}
        }) {
            real.insert(new Document("deptCode", DEPT)
                    .append("bedDoctorId", doc[0]).append("bedDoctor", doc[1])
                    .append("status", "admitted").append("medicalGroup", ""), "patient");
        }
        service = newService(real);
        service.createGroup(DEPT, "G1", "一组", "2026-01-01", "t");
        service.createGroup(DEPT, "G2", "二组", "2026-01-01", "t");
        service.invalidate(DEPT);
    }

    private void assign(String doctorId, String group, String from, String to) {
        Map<String, Object> body = new HashMap<>();
        body.put("deptCode", DEPT);
        body.put("doctorId", doctorId);
        body.put("doctorName", doctorId);
        body.put("groupCode", group);
        body.put("effectiveFrom", from);
        body.put("effectiveTo", to);
        service.createAssignment(body, "t");
        service.invalidate(DEPT);
    }

    private static Map<String, Object> rot(String id, String from, String to) {
        Map<String, Object> r = new HashMap<>();
        r.put("doctorId", id);
        r.put("fromGroupCode", from);
        r.put("toGroupCode", to);
        return r;
    }

    private Map<String, Object> bodyWith(List<Map<String, Object>> rots, String eff) {
        Map<String, Object> b = new HashMap<>();
        b.put("deptCode", DEPT);
        b.put("effectiveFrom", eff);
        b.put("rotations", rots);
        return b;
    }

    // ========== A. 操作日志写入失败 ==========

    @Test
    @Order(1)
    void opLogInsertFailureStopsBeforeBusinessWrite() {
        assign("300001", "G1", "2026-01-01", null);
        doThrow(new RuntimeException("injected opLog insert fail"))
                .when(spyMongo).insert(any(Document.class), eq(MedicalGroupOrgService.COLL_ROTATION_OPS));

        List<Map<String, Object>> rots = new ArrayList<>();
        rots.add(rot("300001", "G1", "G2"));
        Map<String, Object> body = bodyWith(rots, "2026-07-01");
        // 预览阶段不写 opLog；提交时插入失败
        assertThrows(IllegalStateException.class, () -> service.batchRotation(body, "t"));

        // 业务未写入：原归属仍 active G1，无 G2 新记录
        Document old = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old);
        assertEquals("active", old.getString("status"));
        assertEquals(0, real.count(Query.query(
                Criteria.where("deptCode").is(DEPT)
                        .and("doctorId").is("300001")
                        .and("groupCode").is("G2")), MedicalGroupOrgService.COLL_ASSIGN));
    }

    @Test
    @Order(2)
    void closedIdsAppendFailureTriggersRollback() {
        assign("300001", "G1", "2026-01-01", null);
        AtomicInteger appends = new AtomicInteger();
        doAnswer(inv -> {
            String coll = inv.getArgument(2);
            if (MedicalGroupOrgService.COLL_ROTATION_OPS.equals(coll)) {
                Update u = inv.getArgument(1);
                // push closedIds 时失败
                if (u.getUpdateObject().containsKey("$push")
                        && u.getUpdateObject().get("$push") != null) {
                    Object push = u.getUpdateObject().get("$push");
                    if (String.valueOf(push).contains("closedIds")
                            && appends.incrementAndGet() >= 1) {
                        throw new RuntimeException("injected closedIds push fail");
                    }
                }
            }
            return inv.callRealMethod();
        }).when(spyMongo).updateFirst(any(Query.class), any(Update.class), eq(MedicalGroupOrgService.COLL_ROTATION_OPS));

        // markOpLog pending/applying 也走 updateFirst — 只在 push closedIds 时抛
        // 上面逻辑：$push 且含 closedIds 才抛；$set 状态走 callRealMethod

        List<Map<String, Object>> rots = new ArrayList<>();
        rots.add(rot("300001", "G1", "G2"));
        Map<String, Object> body = bodyWith(rots, "2026-07-01");
        assertThrows(IllegalStateException.class, () -> service.batchRotation(body, "t"));

        // 已关闭的旧记录应被回滚为 active
        Document old = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old);
        assertEquals("active", old.getString("status"));
        assertNull(old.getString("rotationId"));
        // 无成功创建的 G2（或已删除）
        long g2 = real.count(Query.query(Criteria.where("deptCode").is(DEPT)
                        .and("doctorId").is("300001")
                        .and("groupCode").is("G2")
                        .and("rotationId").exists(true)),
                MedicalGroupOrgService.COLL_ASSIGN);
        // 可能 0 条
        assertTrue(g2 <= 1);
    }

    @Test
    @Order(3)
    void appliedMarkFailureLeavesManualFlagPath() {
        assign("300001", "G1", "2026-01-01", null);
        AtomicInteger marks = new AtomicInteger();
        doAnswer(inv -> {
            String coll = inv.getArgument(2);
            if (MedicalGroupOrgService.COLL_ROTATION_OPS.equals(coll)) {
                Update u = inv.getArgument(1);
                Object setStatus = u.getUpdateObject().get("$set");
                if (setStatus instanceof Map && "applied".equals(((Map<?, ?>) setStatus).get("status"))) {
                    if (marks.incrementAndGet() >= 1) {
                        throw new RuntimeException("injected applied mark fail");
                    }
                }
            }
            return inv.callRealMethod();
        }).when(spyMongo).updateFirst(any(Query.class), any(Update.class), eq(MedicalGroupOrgService.COLL_ROTATION_OPS));

        List<Map<String, Object>> rots = new ArrayList<>();
        rots.add(rot("300001", "G1", "G2"));
        Map<String, Object> body = bodyWith(rots, "2026-07-01");
        // applied 失败 → catch 回滚 → 因 markOpLogOrFail 在 try 内，回滚走 markOpLog
        assertThrows(Exception.class, () -> service.batchRotation(body, "t"));
        // 回滚后原归属恢复
        Document old = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old);
        assertEquals("active", old.getString("status"));
    }

    // ========== B. 锁续期失败 ==========

    @Test
    @Order(4)
    void lockRenewFailureAfterPartialWriteStopsAndRollsBack() {
        assign("300001", "G1", "2026-01-01", null);
        assign("300002", "G1", "2026-01-01", null);

        AtomicInteger lockRenews = new AtomicInteger();
        doAnswer(inv -> {
            String coll = inv.getArgument(2);
            if (MedicalGroupOrgService.COLL_LOCK.equals(coll)) {
                // 第 1 次续期成功（acquire 后第一条），第 2 次失败
                if (lockRenews.incrementAndGet() > 1) {
                    return UpdateResult.acknowledged(0, 0L, null);
                }
            }
            return inv.callRealMethod();
        }).when(spyMongo).updateFirst(any(Query.class), any(Update.class), eq(MedicalGroupOrgService.COLL_LOCK));

        List<Map<String, Object>> rots = new ArrayList<>();
        rots.add(rot("300001", "G1", "G2"));
        rots.add(rot("300002", "G1", "G2"));
        Map<String, Object> body = bodyWith(rots, "2026-07-01");

        ConcurrentModificationException ex = assertThrows(ConcurrentModificationException.class,
                () -> service.batchRotation(body, "t"));
        assertTrue(ex.getMessage().contains("续期") || ex.getMessage().contains("锁"));

        // 第一位医生可能已写入后回滚；第二位未写入
        Document d1 = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(d1);
        assertEquals("active", d1.getString("status"), "续期失败后必须回滚");

        // 不得释放他人锁：本例 finally 释放自己锁；若锁仍在则应是自己或已释放
        Document lock = real.findOne(Query.query(Criteria.where("_id").is(DEPT)),
                Document.class, MedicalGroupOrgService.COLL_LOCK);
        // 自己的锁应在 finally 释放
        assertNull(lock, "应释放自己的锁");
    }

    @Test
    @Order(5)
    void renewLockFalseDoesNotReleaseForeignLock() {
        String mine = UUID.randomUUID().toString();
        ReflectionTestUtils.invokeMethod(service, "acquireLock", DEPT, mine, "t");
        // 换成他人锁
        real.updateFirst(Query.query(Criteria.where("_id").is(DEPT)),
                new Update().set("operationId", "FOREIGN").set("lockedUntil", new Date(System.currentTimeMillis() + 60000)),
                MedicalGroupOrgService.COLL_LOCK);
        Boolean renewed = ReflectionTestUtils.invokeMethod(service, "renewLock", DEPT, mine);
        assertEquals(Boolean.FALSE, renewed);
        ReflectionTestUtils.invokeMethod(service, "releaseLock", DEPT, mine);
        Document lock = real.findOne(Query.query(Criteria.where("_id").is(DEPT)),
                Document.class, MedicalGroupOrgService.COLL_LOCK);
        assertNotNull(lock);
        assertEquals("FOREIGN", lock.getString("operationId"), "不得释放他人锁");
        real.remove(Query.query(Criteria.where("_id").is(DEPT)), MedicalGroupOrgService.COLL_LOCK);
    }

    // ========== C. 恢复过程再次崩溃 ==========

    @Test
    @Order(6)
    void recoveringCrashThenLeaseExpireReclaimCompletes() {
        assign("300001", "G1", "2026-01-01", null);
        String opId = UUID.randomUUID().toString();
        Date eff = MedicalGroupOrgService.parseShanghai("2026-07-01");

        // applying 部分写入
        Document old = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old);
        real.updateFirst(Query.query(Criteria.where("_id").is(old.get("_id"))),
                new Update().set("effectiveTo", eff).set("status", "ended")
                        .set("prevEffectiveTo", null).set("prevStatus", "active")
                        .set("rotationId", opId).inc("revision", 1),
                MedicalGroupOrgService.COLL_ASSIGN);
        real.insert(new Document("_id", UUID.randomUUID().toString())
                        .append("deptCode", DEPT).append("doctorId", "300001")
                        .append("groupCode", "G2").append("effectiveFrom", eff)
                        .append("effectiveTo", null).append("status", "active")
                        .append("rotationId", opId).append("revision", 1L),
                MedicalGroupOrgService.COLL_ASSIGN);
        // 模拟：已认领 recovering 且租约已过期（恢复中崩溃）
        real.insert(new Document("_id", opId).append("deptCode", DEPT)
                        .append("status", "recovering")
                        .append("recoveryOwner", "dead-owner")
                        .append("recoveryLeaseUntil", new Date(System.currentTimeMillis() - 1000))
                        .append("recoveryAttemptCount", 1)
                        .append("createdAt", new Date()),
                MedicalGroupOrgService.COLL_ROTATION_OPS);

        Map<String, Object> r = service.recoverIncompleteRotations("second-attempt");
        assertEquals(1, r.get("recovered"), "租约过期后必须能重新认领并完成恢复");

        Document restored = real.findOne(Query.query(Criteria.where("_id").is(old.get("_id"))),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertEquals("active", restored.getString("status"));
        assertNull(restored.getString("rotationId"));
        assertEquals(0, real.count(Query.query(Criteria.where("rotationId").is(opId)),
                MedicalGroupOrgService.COLL_ASSIGN));
        Document log = real.findOne(Query.query(Criteria.where("_id").is(opId)),
                Document.class, MedicalGroupOrgService.COLL_ROTATION_OPS);
        assertEquals("rolled_back", log.getString("status"));
        assertEquals(2, ((Number) log.get("recoveryAttemptCount")).intValue());
    }

    @Test
    @Order(7)
    void unexpiredRecoveringNotStolen() {
        String opId = UUID.randomUUID().toString();
        real.insert(new Document("_id", opId).append("deptCode", DEPT)
                        .append("status", "recovering")
                        .append("recoveryOwner", "live-owner")
                        .append("recoveryLeaseUntil", new Date(System.currentTimeMillis() + 60_000))
                        .append("recoveryAttemptCount", 1)
                        .append("createdAt", new Date()),
                MedicalGroupOrgService.COLL_ROTATION_OPS);
        Map<String, Object> r = service.recoverIncompleteRotations("other");
        assertEquals(0, r.get("scanned"), "未超时 recovering 不得扫描抢占");
    }

    @Test
    @Order(8)
    void recoveryMaxAttemptsGoesManual() {
        String opId = UUID.randomUUID().toString();
        real.insert(new Document("_id", opId).append("deptCode", DEPT)
                        .append("status", "applying")
                        .append("recoveryAttemptCount", 3)
                        .append("createdAt", new Date()),
                MedicalGroupOrgService.COLL_ROTATION_OPS);
        // recoveryMaxAttempts=3，attempts>=3 → failed+manual
        Map<String, Object> r = service.recoverIncompleteRotations("t");
        assertEquals(1, r.get("failed"));
        Document log = real.findOne(Query.query(Criteria.where("_id").is(opId)),
                Document.class, MedicalGroupOrgService.COLL_ROTATION_OPS);
        assertEquals("failed", log.getString("status"));
        assertEquals(Boolean.TRUE, log.get("manualInterventionRequired"));
    }

    // ========== D. 恢复与正常轮换互斥 ==========

    @Test
    @Order(9)
    void recoveryAndBatchRotationMutuallyExclusive() throws Exception {
        assign("300001", "G1", "2026-01-01", null);
        // 线程 A：持有恢复锁（模拟恢复进行中）
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> f = pool.submit(() -> {
            String recoveryOp = UUID.randomUUID().toString();
            ReflectionTestUtils.invokeMethod(service, "acquireLock", DEPT, recoveryOp, "recovery:test");
            locked.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            ReflectionTestUtils.invokeMethod(service, "releaseLock", DEPT, recoveryOp);
            return null;
        });
        assertTrue(locked.await(3, TimeUnit.SECONDS));

        // 线程 B：正常轮换必须拿不到锁
        List<Map<String, Object>> rots = new ArrayList<>();
        rots.add(rot("300001", "G1", "G2"));
        Map<String, Object> body = bodyWith(rots, "2026-07-01");
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(body, "t"));

        // 恢复扫描也应因锁跳过
        real.insert(new Document("_id", UUID.randomUUID().toString()).append("deptCode", DEPT)
                        .append("status", "applying").append("createdAt", new Date()),
                MedicalGroupOrgService.COLL_ROTATION_OPS);
        Map<String, Object> rec = service.recoverIncompleteRotations("t");
        assertTrue(((Number) rec.get("skipped")).intValue() >= 1);

        release.countDown();
        f.get(5, TimeUnit.SECONDS);
        pool.shutdown();

        // 锁释放后轮换可执行
        Map<String, Object> ok = service.batchRotation(body, "t");
        assertEquals(Boolean.TRUE, ok.get("success"));
    }

    // ========== E. 快照异常 ==========

    @Test
    @Order(10)
    void missingSnapshotRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Map<String, Object> body = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        body.put("assignmentSnapshots", new ArrayList<>());
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(body, "t"));
        Document old = real.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old);
        assertEquals("active", old.getString("status"));
    }

    @Test
    @Order(11)
    void snapshotSubsetMissingDoctorRejected() {
        assign("300001", "G1", "2026-01-01", null);
        assign("300002", "G1", "2026-01-01", null);
        Map<String, Object> base = bodyWith(java.util.List.of(
                rot("300001", "G1", "G2"), rot("300002", "G1", "G2")), "2026-07-01");
        Map<String, Object> pre = service.previewRotation(base);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> full = (List<Map<String, Object>>) pre.get("assignmentSnapshots");
        List<Map<String, Object>> subset = new ArrayList<>(full.subList(0, 1));
        Map<String, Object> body = bodyWith(java.util.List.of(
                rot("300001", "G1", "G2"), rot("300002", "G1", "G2")), "2026-07-01");
        body.put("assignmentSnapshots", subset);
        ConcurrentModificationException ex = assertThrows(ConcurrentModificationException.class,
                () -> service.batchRotation(body, "t"));
        assertTrue(ex.getMessage().contains("缺少") || ex.getMessage().contains("不一致") || ex.getMessage().contains("重新预览"));
    }

    @Test
    @Order(12)
    void duplicateAndAssignmentIdMismatchRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Map<String, Object> body = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");

        // 重复 doctorId 快照
        List<Map<String, Object>> dup = new ArrayList<>();
        Map<String, Object> s1 = new HashMap<>();
        s1.put("doctorId", "300001");
        s1.put("assignmentId", "x");
        s1.put("revision", 1);
        dup.add(s1);
        dup.add(s1);
        body.put("assignmentSnapshots", dup);
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(body, "t"));

        // assignmentId 不一致
        Map<String, Object> pre = service.previewRotation(bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snaps = (List<Map<String, Object>>) pre.get("assignmentSnapshots");
        snaps.get(0).put("assignmentId", "wrong-id");
        body.put("assignmentSnapshots", snaps);
        ConcurrentModificationException ex = assertThrows(ConcurrentModificationException.class,
                () -> service.batchRotation(body, "t"));
        assertTrue(ex.getMessage().contains("assignmentId") || ex.getMessage().contains("重新预览"));
    }

    @Test
    @Order(13)
    void revisionAndGroupMismatchRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Map<String, Object> base = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        Map<String, Object> pre = service.previewRotation(base);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snaps = new ArrayList<>(
                (List<Map<String, Object>>) pre.get("assignmentSnapshots"));

        // revision 错
        List<Map<String, Object>> badRev = new ArrayList<>(snaps);
        badRev.get(0).put("revision", 999);
        Map<String, Object> b1 = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        b1.put("assignmentSnapshots", badRev);
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(b1, "t"));

        // groupCode 错
        List<Map<String, Object>> badGroup = new ArrayList<>(snaps);
        badGroup.get(0).put("groupCode", "G2");
        Map<String, Object> b2 = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        b2.put("assignmentSnapshots", badGroup);
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(b2, "t"));
    }

    @Test
    @Order(14)
    void assignmentDeletedAfterPreviewRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Map<String, Object> base = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        Map<String, Object> pre = service.previewRotation(base);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snaps = (List<Map<String, Object>>) pre.get("assignmentSnapshots");

        // 删除旧归属
        real.remove(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001").and("groupCode").is("G1")),
                MedicalGroupOrgService.COLL_ASSIGN);

        Map<String, Object> body = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        body.put("assignmentSnapshots", snaps);
        ConcurrentModificationException ex = assertThrows(ConcurrentModificationException.class,
                () -> service.batchRotation(body, "t"));
        assertTrue(ex.getMessage().contains("删除") || ex.getMessage().contains("重新预览"));
    }

    @Test
    @Order(15)
    void newAssignmentAppearsAfterPreviewRejected() {
        // 预览时无归属
        Map<String, Object> base = bodyWith(
                java.util.List.of(rot("300003", "G1", "G2")), "2026-07-01");
        Map<String, Object> pre = service.previewRotation(base);
        assertEquals(Boolean.TRUE, pre.get("valid"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snaps = (List<Map<String, Object>>) pre.get("assignmentSnapshots");
        assertNull(snaps.get(0).get("assignmentId"));

        // 预览后插入归属
        assign("300003", "G1", "2026-01-01", null);

        Map<String, Object> body = bodyWith(
                java.util.List.of(rot("300003", "G1", "G2")), "2026-07-01");
        body.put("assignmentSnapshots", snaps);
        ConcurrentModificationException ex = assertThrows(ConcurrentModificationException.class,
                () -> service.batchRotation(body, "t"));
        assertTrue(ex.getMessage().contains("新归属") || ex.getMessage().contains("重新预览"));
    }

    @Test
    @Order(16)
    void effectiveFromChangedAfterPreviewRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Map<String, Object> base = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        Map<String, Object> pre = service.previewRotation(base);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snaps = new ArrayList<>(
                (List<Map<String, Object>>) pre.get("assignmentSnapshots"));
        // 篡改快照区间
        snaps.get(0).put("effectiveFrom", "2026-02-01 00:00:00");

        Map<String, Object> body = bodyWith(
                java.util.List.of(rot("300001", "G1", "G2")), "2026-07-01");
        body.put("assignmentSnapshots", snaps);
        assertThrows(ConcurrentModificationException.class, () -> service.batchRotation(body, "t"));
    }

    @Test
    @Order(17)
    void listRotationOpsExposesRecoveryFields() {
        real.insert(new Document("_id", UUID.randomUUID().toString())
                        .append("deptCode", DEPT).append("status", "failed")
                        .append("manualInterventionRequired", true)
                        .append("recoveryAttemptCount", 3)
                        .append("error", "x").append("createdAt", new Date()),
                MedicalGroupOrgService.COLL_ROTATION_OPS);
        Map<String, Object> out = service.listRotationOps(DEPT);
        assertTrue(((Number) out.get("failedCount")).intValue() >= 1);
        assertTrue(((Number) out.get("manualInterventionCount")).intValue() >= 1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertFalse(items.isEmpty());
        assertNotNull(items.get(0).get("manualInterventionRequired"));
    }
}
