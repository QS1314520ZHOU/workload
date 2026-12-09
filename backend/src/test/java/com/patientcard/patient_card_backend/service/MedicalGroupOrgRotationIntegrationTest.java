package com.patientcard.patient_card_backend.service;

import org.bson.Document;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 MongoDB 集成测试（本地 127.0.0.1:27017，独立测试库）。
 * 无 Mongo 时整类跳过，不伪造数据。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MedicalGroupOrgRotationIntegrationTest {

    private static final String DB = "workload_v2_rot_test";
    private static MongoTemplate mongo;
    private static MedicalGroupOrgService service;
    private static boolean mongoUp = false;

    private static final String DEPT = "TEST_ROT_DEPT";
    private static final String KEY = "test-key";

    @BeforeAll
    static void setup() {
        try {
            mongo = new MongoTemplate(new SimpleMongoClientDatabaseFactory("mongodb://127.0.0.1:27017/" + DB));
            mongo.getDb().runCommand(new Document("ping", 1));
            mongoUp = true;
        } catch (Exception e) {
            mongoUp = false;
            return;
        }
        DepartmentGroupMappingService display = new DepartmentGroupMappingService(mongo, KEY);
        service = new MedicalGroupOrgService(mongo, display, KEY);
        ReflectionTestUtils.setField(service, "patientCollection", "patient");
    }

    @AfterAll
    static void cleanup() {
        if (mongoUp && mongo != null) {
            try {
                mongo.getDb().drop();
            } catch (Exception ignore) {
                // noop
            }
        }
    }

    @BeforeEach
    void resetData() {
        Assumptions.assumeTrue(mongoUp, "MongoDB 不可用");
        mongo.getDb().getCollection(MedicalGroupOrgService.COLL_ASSIGN).drop();
        mongo.getDb().getCollection(MedicalGroupOrgService.COLL_GROUPS).drop();
        mongo.getDb().getCollection(MedicalGroupOrgService.COLL_LOCK).drop();
        mongo.getDb().getCollection(MedicalGroupOrgService.COLL_ROTATION_OPS).drop();
        mongo.getDb().getCollection(MedicalGroupOrgService.COLL_AUDIT).drop();
        mongo.getDb().getCollection("patient").drop();

        for (String[] doc : new String[][]{
                {"300001", "甲医生"}, {"300002", "乙医生"},
                {"300003", "丙医生"}, {"300004", "丁医生"}
        }) {
            mongo.insert(new Document("deptCode", DEPT)
                    .append("bedDoctorId", doc[0])
                    .append("bedDoctor", doc[1])
                    .append("status", "admitted")
                    .append("medicalGroup", ""), "patient");
        }
        service.createGroup(DEPT, "G1", "一组", "2026-01-01", "tester");
        service.createGroup(DEPT, "G2", "二组", "2026-01-01", "tester");
        service.invalidate(DEPT);
    }

    private Map<String, Object> assign(String doctorId, String group, String from, String to) {
        Map<String, Object> body = new HashMap<>();
        body.put("deptCode", DEPT);
        body.put("doctorId", doctorId);
        body.put("doctorName", doctorId);
        body.put("groupCode", group);
        body.put("effectiveFrom", from);
        body.put("effectiveTo", to);
        return service.createAssignment(body, "tester");
    }

    private Map<String, Object> rotation(Date effFrom, Object... doctorTriples) {
        List<Map<String, Object>> rots = new ArrayList<>();
        for (int i = 0; i < doctorTriples.length; i += 3) {
            Map<String, Object> r = new HashMap<>();
            r.put("doctorId", doctorTriples[i]);
            r.put("fromGroupCode", doctorTriples[i + 1]);
            r.put("toGroupCode", doctorTriples[i + 2]);
            rots.add(r);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("deptCode", DEPT);
        body.put("effectiveFrom", MedicalGroupOrgService.fmt(effFrom));
        body.put("reason", "test");
        body.put("rotations", rots);
        return body;
    }

    private Document findAssign(String doctorId, String group) {
        return mongo.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is(doctorId)
                .and("groupCode").is(group)), Document.class, MedicalGroupOrgService.COLL_ASSIGN);
    }

    @Test
    @Order(1)
    void currentRotationSucceedsAndClosesOldAssignment() {
        assign("300001", "G1", "2026-01-01", null);
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        Map<String, Object> result = service.batchRotation(rotation(eff, "300001", "G1", "G2"), "tester");
        assertEquals(Boolean.TRUE, result.get("success"));

        Document old = findAssign("300001", "G1");
        assertNotNull(old);
        assertEquals("ended", old.getString("status"));
        assertNotNull(old.get("effectiveTo"));

        Document neu = mongo.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001")
                .and("groupCode").is("G2")
                .and("status").is("active")), Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(neu);
        assertNull(neu.get("effectiveTo"));
    }

    @Test
    @Order(2)
    void futureRotationKeepsSemantics() {
        assign("300002", "G1", "2026-01-01", null);
        Date future = MedicalGroupOrgService.parseShanghai("2027-01-01");
        Map<String, Object> result = service.batchRotation(
                rotation(future, "300002", "G1", "G2"), "tester");
        assertEquals(Boolean.TRUE, result.get("success"));

        Document old = findAssign("300002", "G1");
        assertNotNull(old);
        assertEquals(MedicalGroupOrgService.parseShanghai("2027-01-01"), (Date) old.get("effectiveTo"));

        service.invalidate(DEPT);
        assertEquals("一组", service.resolveGroupAt(DEPT, "300002",
                MedicalGroupOrgService.parseShanghai("2026-06-01")).get("groupName"));
        assertEquals("二组", service.resolveGroupAt(DEPT, "300002",
                MedicalGroupOrgService.parseShanghai("2027-06-01")).get("groupName"));
    }

    @Test
    @Order(3)
    void overlappingOtherIntervalRejected() {
        // 当前归属有结束日；其后另有未来区间 → 轮换新开放区间必须被拒绝
        assign("300003", "G1", "2026-01-01", "2026-10-01");
        Map<String, Object> later = new HashMap<>();
        later.put("deptCode", DEPT);
        later.put("doctorId", "300003");
        later.put("groupCode", "G2");
        later.put("effectiveFrom", "2026-11-01");
        later.put("effectiveTo", null);
        service.createAssignment(later, "tester");

        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        assertThrows(IllegalArgumentException.class, () ->
                service.batchRotation(rotation(eff, "300003", "G1", "G2"), "tester"));
        // 原归属未被破坏
        Document a = findAssign("300003", "G1");
        assertNotNull(a);
        assertEquals("active", a.getString("status"));
    }

    @Test
    @Order(4)
    void noCurrentAssignmentStillWorks() {
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        Map<String, Object> result = service.batchRotation(
                rotation(eff, "300004", null, "G1"), "tester");
        assertEquals(Boolean.TRUE, result.get("success"));
        assertNotNull(findAssign("300004", "G1"));
    }

    @Test
    @Order(5)
    void duplicateDoctorInBatchRejected() {
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        assertThrows(IllegalArgumentException.class, () ->
                service.batchRotation(rotation(eff,
                        "300001", "G1", "G2",
                        "300001", "G1", "G2"), "tester"));
    }

    @Test
    @Order(6)
    void invalidTargetGroupRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        assertThrows(IllegalArgumentException.class, () ->
                service.batchRotation(rotation(eff, "300001", "G1", "G_NOPE"), "tester"));
        Document old = mongo.findOne(Query.query(Criteria.where("deptCode").is(DEPT)
                .and("doctorId").is("300001")
                .and("groupCode").is("G1")
                .and("status").is("active")), Document.class, MedicalGroupOrgService.COLL_ASSIGN);
        assertNotNull(old, "失败不得破坏原归属");
    }

    @Test
    @Order(7)
    void groupMismatchRejected() {
        assign("300001", "G1", "2026-01-01", null);
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        assertThrows(IllegalArgumentException.class, () ->
                service.batchRotation(rotation(eff, "300001", "G2", "G1"), "tester"));
    }

    @Test
    @Order(8)
    void lockCompetesAndDoesNotReleaseForeignLock() {
        assign("300001", "G1", "2026-01-01", null);
        Date eff = MedicalGroupOrgService.parseShanghai("2026-06-01");
        mongo.insert(new Document("_id", DEPT)
                        .append("operationId", "OTHER_OP")
                        .append("lockedUntil", new Date(System.currentTimeMillis() + 60_000))
                        .append("lockedAt", new Date()),
                MedicalGroupOrgService.COLL_LOCK);

        assertThrows(ConcurrentModificationException.class, () ->
                service.batchRotation(rotation(eff, "300001", "G1", "G2"), "tester"));

        Document still = mongo.findOne(Query.query(Criteria.where("_id").is(DEPT)),
                Document.class, MedicalGroupOrgService.COLL_LOCK);
        assertNotNull(still, "不得释放他人锁");
        assertEquals("OTHER_OP", still.getString("operationId"));
    }

    @Test
    @Order(9)
    void previewFullBeforeAfterAndDuplicateDetection() {
        assign("300001", "G1", "2026-01-01", null);
        assign("300002", "G1", "2026-01-01", null);
        assign("300003", "G2", "2026-01-01", null);

        Map<String, Object> body = new HashMap<>();
        body.put("deptCode", DEPT);
        body.put("effectiveFrom", "2026-06-01");
        List<Map<String, Object>> rots = new ArrayList<>();
        Map<String, Object> r1 = new HashMap<>();
        r1.put("doctorId", "300001");
        r1.put("fromGroupCode", "G1");
        r1.put("toGroupCode", "G2");
        rots.add(r1);
        Map<String, Object> r2 = new HashMap<>();
        r2.put("doctorId", "300001");
        r2.put("fromGroupCode", "G1");
        r2.put("toGroupCode", "G2");
        rots.add(r2);
        body.put("rotations", rots);

        Map<String, Object> preview = service.previewRotation(body);
        @SuppressWarnings("unchecked")
        Map<String, List<String>> before = (Map<String, List<String>>) preview.get("before");
        assertNotNull(before);
        int beforeTotal = before.values().stream().mapToInt(List::size).sum();
        assertEquals(3, beforeTotal, "before 必须是生效点完整分布，不得重复追加");
        assertTrue(String.valueOf(preview.get("errors")).contains("重复医生")
                        || Boolean.TRUE.equals(preview.get("duplicateDoctors")),
                "应检测重复医生");
        assertEquals(Boolean.FALSE, preview.get("valid"));
    }

    @Test
    @Order(10)
    void resolveGroupAtUsesHistoryNotCurrentMedicalGroup() {
        assign("300001", "G1", "2026-01-01", "2026-11-01");
        assign("300001", "G2", "2026-11-01", null);
        mongo.updateFirst(Query.query(Criteria.where("deptCode").is(DEPT)
                        .and("bedDoctorId").is("300001")),
                new org.springframework.data.mongodb.core.query.Update().set("medicalGroup", "九组"),
                "patient");
        service.invalidate(DEPT);
        assertEquals("一组", service.resolveGroupAt(DEPT, "300001",
                MedicalGroupOrgService.parseShanghai("2026-10-01")).get("groupName"));
        assertEquals("二组", service.resolveGroupAt(DEPT, "300001",
                MedicalGroupOrgService.parseShanghai("2026-11-15")).get("groupName"));
    }

    @Test
    @Order(11)
    void missingDoctorHistoryResolvesUnassigned() {
        service.invalidate(DEPT);
        assertEquals(MedicalGroupOrgService.UNASSIGNED,
                service.resolveGroupAt(DEPT, "999999",
                        MedicalGroupOrgService.parseShanghai("2026-06-01")).get("groupName"));
        assertEquals(MedicalGroupOrgService.UNASSIGNED,
                service.resolveGroupAt(DEPT, null,
                        MedicalGroupOrgService.parseShanghai("2026-06-01")).get("groupName"));
    }

    @Test
    @Order(12)
    void wholeGroupRotationTwoGroupsSwap() {
        // 甲乙在 G1，丙丁在 G2；整组对调
        assign("300001", "G1", "2026-01-01", null);
        assign("300002", "G1", "2026-01-01", null);
        assign("300003", "G2", "2026-01-01", null);
        assign("300004", "G2", "2026-01-01", null);
        Date eff = MedicalGroupOrgService.parseShanghai("2026-07-01");
        Map<String, Object> result = service.batchRotation(rotation(eff,
                "300001", "G1", "G2",
                "300002", "G1", "G2",
                "300003", "G2", "G1",
                "300004", "G2", "G1"), "tester");
        assertEquals(Boolean.TRUE, result.get("success"));
        service.invalidate(DEPT);
        assertEquals("二组", service.resolveGroupAt(DEPT, "300001",
                MedicalGroupOrgService.parseShanghai("2026-08-01")).get("groupName"));
        assertEquals("一组", service.resolveGroupAt(DEPT, "300003",
                MedicalGroupOrgService.parseShanghai("2026-08-01")).get("groupName"));
        // 轮换前仍为原组
        assertEquals("一组", service.resolveGroupAt(DEPT, "300001",
                MedicalGroupOrgService.parseShanghai("2026-06-01")).get("groupName"));
    }
}
