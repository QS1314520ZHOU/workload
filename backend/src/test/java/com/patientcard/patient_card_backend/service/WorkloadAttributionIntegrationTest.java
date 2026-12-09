package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadResponse;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 工作量归属集成测试（本地 Mongo + 测试库）。
 */
class WorkloadAttributionIntegrationTest {

    private static final String DB = "workload_v2_attr_test";
    private static final String DEPT = "TEST_ATTR_DEPT";
    private static MongoTemplate smart;
    private static MongoTemplate center;
    private static MedicalGroupOrgService org;
    private static WorkloadService workload;
    private static boolean mongoUp = false;

    @BeforeAll
    static void setup() {
        try {
            smart = new MongoTemplate(new SimpleMongoClientDatabaseFactory("mongodb://127.0.0.1:27017/" + DB));
            smart.getDb().runCommand(new Document("ping", 1));
            center = new MongoTemplate(new SimpleMongoClientDatabaseFactory("mongodb://127.0.0.1:27017/" + DB));
            mongoUp = true;
        } catch (Exception e) {
            mongoUp = false;
            return;
        }
        DepartmentGroupMappingService display = new DepartmentGroupMappingService(smart, "k");
        org = new MedicalGroupOrgService(smart, display, "k");
        ReflectionTestUtils.setField(org, "patientCollection", "patient");

        @SuppressWarnings("unchecked")
        ObjectProvider<MongoTemplate> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(center);

        workload = new WorkloadService(smart, provider, display, org);
        ReflectionTestUtils.setField(workload, "patientCollection", "patient");
        ReflectionTestUtils.setField(workload, "zyyzCollection", "VI_ICU_ZYYZ");
        ReflectionTestUtils.setField(workload, "maxPids", 10000);
    }

    @AfterAll
    static void cleanup() {
        if (mongoUp && smart != null) {
            try {
                smart.getDb().drop();
            } catch (Exception ignore) {
                // noop
            }
        }
    }

    @BeforeEach
    void reset() {
        Assumptions.assumeTrue(mongoUp, "MongoDB 不可用");
        smart.getDb().getCollection("patient").drop();
        smart.getDb().getCollection("VI_ICU_ZYYZ").drop();
        smart.getDb().getCollection(MedicalGroupOrgService.COLL_GROUPS).drop();
        smart.getDb().getCollection(MedicalGroupOrgService.COLL_ASSIGN).drop();
        smart.getDb().getCollection(MedicalGroupOrgService.COLL_LOCK).drop();
        smart.getDb().getCollection(MedicalGroupOrgService.COLL_ROTATION_OPS).drop();
        org.invalidate(DEPT);

        org.createGroup(DEPT, "G1", "一组", "2026-01-01", "t");
        org.createGroup(DEPT, "G2", "二组", "2026-01-01", "t");
        // 医生须先存在于 patient，createAssignment 才会校验通过
        for (String id : new String[]{"300001", "300002"}) {
            smart.insert(new Document("deptCode", DEPT)
                    .append("bedDoctorId", id)
                    .append("bedDoctor", "doc" + id)
                    .append("status", "admitted")
                    .append("medicalGroup", ""), "patient");
        }
    }

    private static Date day(int y, int m, int d) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        c.clear();
        c.set(y, m - 1, d, 0, 0, 0);
        return c.getTime();
    }

    private void assign(String doctorId, String group, Date from, Date to) {
        Map<String, Object> body = new HashMap<>();
        body.put("deptCode", DEPT);
        body.put("doctorId", doctorId);
        body.put("groupCode", group);
        body.put("effectiveFrom", MedicalGroupOrgService.fmt(from));
        body.put("effectiveTo", to == null ? null : MedicalGroupOrgService.fmt(to));
        org.createAssignment(body, "t");
        org.invalidate(DEPT);
    }

    private void insertPatient(String hisPid, String bedDoctorId, String medicalGroup,
                               Date admit, String status) {
        smart.insert(new Document("deptCode", DEPT)
                .append("hisPid", hisPid)
                .append("bedDoctorId", bedDoctorId)
                .append("bedDoctor", "n-" + bedDoctorId)
                .append("medicalGroup", medicalGroup)
                .append("status", status)
                .append("icuAdmissionTime", admit), "patient");
    }

    private void insertOrder(String pid, String orderName, Date orderTime,
                             String orderDoctorID, String status, String orderID) {
        smart.insert(new Document("pid", pid)
                .append("orderName", orderName)
                .append("orderTime", orderTime)
                .append("orderDoctorID", orderDoctorID)
                .append("orderDoctor", "doc-" + orderDoctorID)
                .append("status", status)
                .append("orderID", orderID), "VI_ICU_ZYYZ");
    }

    @Test
    void patientEventsWithoutHistoryGoUnassigned() {
        insertPatient("H1", "300001", "一组", day(2026, 10, 5), "admitted");
        MedicalGroupWorkloadResponse r = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        assertTrue(r.isSuccess());
        assertEquals(1, r.getSummary().getAdmissionCount());
        assertTrue(r.getGroups().stream().anyMatch(g ->
                MedicalGroupOrgService.UNASSIGNED.equals(g.getGroupName())
                        && g.getCounts().getAdmissionCount() == 1));
        assertTrue(r.getQualityNotes().stream().anyMatch(n -> n.contains("P0-2") || n.contains("未归属")));
    }

    @Test
    void changingBedDoctorIdDoesNotChangeHistoricalAttribution() {
        assign("300001", "G1", day(2026, 1, 1), null);
        insertPatient("H1", "300001", "一组", day(2026, 10, 5), "admitted");
        MedicalGroupWorkloadResponse r1 = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        smart.updateFirst(Query.query(Criteria.where("hisPid").is("H1")),
                new Update().set("bedDoctorId", "300002").set("medicalGroup", "二组"),
                "patient");
        MedicalGroupWorkloadResponse r2 = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        assertEquals(r1.getSummary().getAdmissionCount(), r2.getSummary().getAdmissionCount());
        assertTrue(r1.getGroups().stream().allMatch(g ->
                MedicalGroupOrgService.UNASSIGNED.equals(g.getGroupName())));
        assertTrue(r2.getGroups().stream().allMatch(g ->
                MedicalGroupOrgService.UNASSIGNED.equals(g.getGroupName())));
    }

    @Test
    void orderDoctorIdIsOrderingDoctorQualityNote() {
        assign("300001", "G1", day(2026, 1, 1), null);
        insertPatient("H1", "300001", "一组", day(2026, 10, 5), "admitted");
        insertOrder("H1", "深静脉穿刺置管术1.000次", day(2026, 10, 6),
                "300001", "已执行", "O1");
        MedicalGroupWorkloadResponse r = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        assertTrue(r.isSuccess());
        assertEquals(1, r.getSummary().getDeepVenousPunctureCount());
        assertTrue(r.getGroups().stream().anyMatch(g ->
                "一组".equals(g.getGroupName()) && g.getCounts().getDeepVenousPunctureCount() == 1));
        assertTrue(r.getQualityNotes().stream().anyMatch(n -> n.contains("开立医生")));
    }

    @Test
    void crrtPatientCountedOnceAcrossGroups() {
        assign("300001", "G1", day(2026, 1, 1), null);
        assign("300002", "G2", day(2026, 1, 1), null);
        insertPatient("H1", "300001", "一组", day(2026, 10, 5), "admitted");
        insertOrder("H1", "连续性肾脏替代治疗费8.000小时", day(2026, 10, 6), "300001", "已执行", "C1");
        insertOrder("H1", "连续性肾脏替代治疗费24.000小时", day(2026, 10, 7), "300002", "已执行", "C2");
        insertOrder("H1", "连续性肾脏替代治疗费1.000小时", day(2026, 10, 8), "300001", "已执行", "C3");

        MedicalGroupWorkloadResponse r = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        assertEquals(1, r.getSummary().getCrrtPatientCount());
        int sum = r.getGroups().stream().mapToInt(g -> g.getCounts().getCrrtPatientCount()).sum();
        assertEquals(1, sum);
        assertTrue(r.getGroups().stream().anyMatch(g ->
                "一组".equals(g.getGroupName()) && g.getCounts().getCrrtPatientCount() == 1));
    }

    @Test
    void bronchoscopySameDayNotDoubleCounted() {
        assign("300001", "G1", day(2026, 1, 1), null);
        insertPatient("H1", "300001", "一组", day(2026, 10, 5), "admitted");
        insertOrder("H1", "支气管镜治疗费（常规）1.000次", day(2026, 10, 6), "300001", "已执行", "B1");
        insertOrder("H1", "支气管肺泡灌洗费7.000次", day(2026, 10, 6), "300001", "已执行", "B2");
        insertOrder("H1", "经纤支镜肺泡灌洗诊疗术1.000每个肺段", day(2026, 10, 6), "300001", "已执行", "B3");

        MedicalGroupWorkloadResponse r = workload.load(DEPT,
                "2026-10-01 00:00:00", "2026-11-01 00:00:00");
        assertEquals(1, r.getSummary().getBronchoscopyCount(), "同患者同日纤支镜只计 1 次");
    }

    @Test
    void classifyAndHistoricalDoctorFlags() {
        assertEquals("deep", WorkloadService.classify("深静脉穿刺置管术1.000次"));
        assertEquals("crrt", WorkloadService.classify("连续性肾脏替代治疗费8.000小时"));
        assertFalse(WorkloadService.hasEventTimeResponsibleDoctor(),
                "患者事件不得使用当前 bedDoctorId 冒充历史责任医生");
    }
}
