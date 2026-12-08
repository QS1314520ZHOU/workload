package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadRow;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class WorkloadServiceTest {

    // ---------- 分类：真实医嘱名 ----------

    @Test
    void classifyDeepVenous() {
        assertEquals("deep", WorkloadService.classify("深静脉穿刺置管术1.000次"));
        assertEquals("deep", WorkloadService.classify("深静脉穿刺置管术 渝价规〔2017〕4号 1 次 临时1次"));
        assertNull(WorkloadService.classify("深静脉穿刺护理常规1.000次"));
        assertNull(WorkloadService.classify("*肝素钠注射液 封管用 【深静脉穿刺用】"));
        assertNull(WorkloadService.classify(" 颈内静脉彩超 27日7点40深静脉穿刺 [超声科]"));
    }

    @Test
    void classifyIntubation() {
        assertEquals("intubation", WorkloadService.classify("气管插管术1.000次"));
        assertEquals("intubation", WorkloadService.classify("气管插管1.000支"));
        assertEquals("intubation", WorkloadService.classify("新生儿气管插管术1.000次"));
        assertEquals("intubation", WorkloadService.classify("特殊方法气管插管术1.000次"));
        assertNull(WorkloadService.classify("气管插管护理常规1.000次"));
        assertNull(WorkloadService.classify("气管插管去除1.000次"));
        assertNull(WorkloadService.classify("拔除气管插管1.000次"));
        // 转气切归气管切开，不计入气管插管
        assertEquals("tracheotomy", WorkloadService.classify("气管插管换气管切开1.000次"));
        assertNull(WorkloadService.classify("停*气管插管护理 1 qd"));
    }

    @Test
    void classifyBronchoscopyMergesFeeNames() {
        assertEquals("bronchoscopy", WorkloadService.classify("经纤支镜肺泡灌洗诊疗术1.000每个肺段"));
        assertEquals("bronchoscopy", WorkloadService.classify("经纤支镜治疗1.000次"));
        assertEquals("bronchoscopy", WorkloadService.classify("支气管镜治疗费（常规）1.000次"));
        assertEquals("bronchoscopy", WorkloadService.classify("支气管肺泡灌洗费7.000次"));
        assertEquals("bronchoscopy", WorkloadService.classify("纤维支气管镜检查 渝价〔2004〕143号 1 次"));
        assertNull(WorkloadService.classify("经纤支镜肺泡灌洗诊疗术(增加一个肺段加收)5.000每个肺段"));
        assertNull(WorkloadService.classify("纤支镜细胞学检查  1 次"));
        assertNull(WorkloadService.classify("可控式吸痰管 纤支镜用吸痰瓶"));
    }

    @Test
    void classifyTracheotomy() {
        assertEquals("tracheotomy", WorkloadService.classify("气管切开术1.000次"));
        assertEquals("tracheotomy", WorkloadService.classify("气管切开费1.000次"));
        assertEquals("tracheotomy", WorkloadService.classify("气管插管换气管切开1.000次"));
        assertNull(WorkloadService.classify("气管切开护理1.000日"));
        assertNull(WorkloadService.classify("气管切开套管更换1.000次"));
        assertNull(WorkloadService.classify("气管切开套管/经皮扩张气管切开管套件1.000套"));
    }

    @Test
    void classifyCrrtAndRejectIabp() {
        assertEquals("crrt", WorkloadService.classify("连续性肾脏替代治疗费24.000小时"));
        assertEquals("crrt", WorkloadService.classify("连续性肾脏替代治疗费1.000小时"));
        // 不统计 IABP
        assertNull(WorkloadService.classify("主动脉内球囊反搏安装费1.000次"));
    }

    // ---------- CRRT 患者人数去重 ----------

    @Test
    void crrtOnePatientOneOrderCountsOne() {
        assertEquals(1, WorkloadService.countUniquePatients(List.of("p1")));
    }

    @Test
    void crrtOnePatientTenOrdersCountsOne() {
        List<String> orders = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            orders.add("p1");
        }
        assertEquals(1, WorkloadService.countUniquePatients(orders));
    }

    @Test
    void crrtSamePatientMultiDayCountsOne() {
        // 多天医嘱仍以同一 hisPid 去重
        assertEquals(1, WorkloadService.countUniquePatients(List.of("p1", "p1", "p1")));
    }

    @Test
    void crrtTwoPatientsMultipleOrdersCountsTwo() {
        assertEquals(2, WorkloadService.countUniquePatients(
                List.of("p1", "p1", "p1", "p2", "p2")));
    }

    @Test
    void crrtInvalidOnlyCountsZero() {
        // 无效医嘱在查询层已过滤；此处验证无有效患者时为 0
        assertEquals(0, WorkloadService.countUniquePatients(List.of()));
        assertEquals(0, WorkloadService.countUniquePatients(null));
        assertEquals(0, WorkloadService.countUniquePatients(java.util.Arrays.asList("  ", null)));
    }

    @Test
    void crrtPatientNotSplitAcrossGroups() {
        // 同一患者仅解析到一个医疗组
        String g = WorkloadService.resolveCrrtGroup(java.util.List.of("一组"));
        assertEquals("一组", g);
        String g2 = WorkloadService.resolveCrrtGroup(java.util.Arrays.asList("一组", "一组"));
        assertEquals("一组", g2);
    }

    @Test
    void crrtUnassignedWhenMultipleHistoricalGroups() {
        assertEquals(WorkloadService.UNASSIGNED,
                WorkloadService.resolveCrrtGroup(java.util.List.of("一组", "二组")));
        assertEquals(WorkloadService.UNGROUPED,
                WorkloadService.resolveCrrtGroup(java.util.List.of()));
        assertEquals(WorkloadService.UNGROUPED,
                WorkloadService.resolveCrrtGroup(java.util.List.of(WorkloadService.UNGROUPED)));
    }

    @Test
    void crrtGroupSummaryEqualsPatientSum() {
        // 模拟：组A 2人 + 未归属 1人 + 未分组 0 = 全科 3，且患者不跨组重复
        Map<String, Integer> byGroup = new HashMap<>();
        String g = WorkloadService.resolveCrrtGroup(java.util.List.of("一组"));
        assertEquals("一组", g);
        // p1,p2 → 一组；p3 → 未归属
        for (String pid : List.of("p1", "p2")) {
            byGroup.merge(g, 1, Integer::sum);
        }
        String g3 = WorkloadService.resolveCrrtGroup(java.util.List.of("一组", "二组"));
        byGroup.merge(g3, 1, Integer::sum);

        int sum = byGroup.values().stream().mapToInt(Integer::intValue).sum();
        int unique = WorkloadService.countUniquePatients(List.of("p1", "p2", "p3"));
        assertEquals(3, sum);
        assertEquals(unique, sum);
        assertEquals(2, byGroup.getOrDefault("一组", 0));
        assertEquals(1, byGroup.getOrDefault(WorkloadService.UNASSIGNED, 0));
    }

    // ---------- 排序 / 时间 ----------

    @Test
    void groupSortChineseNumeralsThenUngroupedLast() {
        List<MedicalGroupWorkloadRow> list = new ArrayList<>(List.of(
                row("未分组"), row("三组"), row("王医生"), row("一组"), row("二组"), row("未归属医疗组")));
        list.sort(WorkloadService::compareGroups);
        assertEquals(List.of("一组", "二组", "三组", "王医生", "未归属医疗组", "未分组"),
                list.stream().map(MedicalGroupWorkloadRow::getGroupName).collect(Collectors.toList()));
    }

    @Test
    void parseTimeAcceptsSpaceSeparatedLocal() {
        assertEquals("2023-12-01", WorkloadService.parseTime("2023-12-01 00:00:00").toInstant()
                .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().toString());
    }

    private static MedicalGroupWorkloadRow row(String name) {
        MedicalGroupWorkloadRow r = new MedicalGroupWorkloadRow();
        r.setGroupName(name);
        r.setGroupCode(name);
        return r;
    }
}
