package com.patientcard.patient_card_backend.service;

import org.junit.jupiter.api.Test;

import java.util.Date;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.*;

class MedicalGroupOrgServiceTest {

    private static Date d(long epochMs) {
        return new Date(epochMs);
    }

    private static Date day(int year, int month, int day) {
        java.util.Calendar c = java.util.Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai"));
        c.clear();
        c.set(year, month - 1, day, 0, 0, 0);
        return c.getTime();
    }

    @Test
    void intervalOverlapDetection() {
        Date a1 = day(2026, 10, 1);
        Date a2 = day(2026, 11, 1);
        Date b1 = day(2026, 10, 15);
        Date b2 = day(2026, 12, 1);
        assertTrue(MedicalGroupOrgService.overlaps(a1, a2, b1, b2));
        assertFalse(MedicalGroupOrgService.overlaps(a1, a2, day(2026, 11, 1), day(2026, 12, 1)));
        // open-ended
        assertTrue(MedicalGroupOrgService.overlaps(a1, null, day(2026, 10, 20), day(2026, 11, 5)));
        assertFalse(MedicalGroupOrgService.overlaps(a1, a2, day(2026, 9, 1), day(2026, 10, 1)));
    }

    @Test
    void inRangeHalfOpen() {
        Date from = day(2026, 10, 1);
        Date to = day(2026, 11, 1);
        Date in = day(2026, 10, 31);
        Date endExclusive = day(2026, 11, 1);
        Date before = day(2026, 9, 30);
        assertTrue(MedicalGroupOrgService.inRange(in, from, to));
        assertFalse(MedicalGroupOrgService.inRange(endExclusive, from, to));
        assertFalse(MedicalGroupOrgService.inRange(before, from, to));
        assertTrue(MedicalGroupOrgService.inRange(in, from, null));
    }

    @Test
    void classifyKeepsV1Rules() {
        assertEquals("deep", WorkloadService.classify("深静脉穿刺置管术1.000次"));
        assertEquals("intubation", WorkloadService.classify("气管插管术1.000次"));
        assertEquals("bronchoscopy", WorkloadService.classify("支气管镜治疗费（常规）1.000次"));
        assertEquals("tracheotomy", WorkloadService.classify("气管切开费1.000次"));
        assertEquals("crrt", WorkloadService.classify("连续性肾脏替代治疗费8.000小时"));
        assertNull(WorkloadService.classify("主动脉内球囊反搏安装费1.000次"));
        assertNull(WorkloadService.classify("气管插管护理常规1.000次"));
    }

    @Test
    void crrtPatientDedupeStillWorks() {
        assertEquals(1, WorkloadService.countUniquePatients(java.util.List.of("p1", "p1", "p1")));
        assertEquals(2, WorkloadService.countUniquePatients(java.util.List.of("p1", "p2", "p1")));
        assertEquals(0, WorkloadService.countUniquePatients(java.util.List.of()));
    }

    @Test
    void groupSortUnassignedBeforeUngroupedLast() {
        var a = new com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadRow();
        a.setGroupName("一组");
        a.setGroupCode("一组");
        var u = new com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadRow();
        u.setGroupName(WorkloadService.UNASSIGNED);
        u.setGroupCode(WorkloadService.UNASSIGNED);
        var n = new com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadRow();
        n.setGroupName(WorkloadService.UNGROUPED);
        n.setGroupCode(WorkloadService.UNGROUPED);
        var list = new java.util.ArrayList<>(java.util.List.of(n, u, a));
        list.sort(WorkloadService::compareGroups);
        assertEquals("一组", list.get(0).getGroupName());
        assertEquals(WorkloadService.UNASSIGNED, list.get(1).getGroupName());
        assertEquals(WorkloadService.UNGROUPED, list.get(2).getGroupName());
    }

    @Test
    void parseTimeShanghaiLocal() {
        Date d = MedicalGroupOrgService.parseShanghai("2026-10-01 00:00:00");
        assertNotNull(d);
        Date d2 = MedicalGroupOrgService.parseShanghai(null);
        assertNull(d2);
    }
}
