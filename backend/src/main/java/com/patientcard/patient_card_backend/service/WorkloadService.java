package com.patientcard.patient_card_backend.service;

import com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadResponse;
import com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadRow;
import com.patientcard.patient_card_backend.model.workload.WorkloadCounts;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 医疗组工作量：
 * 收治/转出/出院按 SmartCare.patient；
 * 四类操作次数 + CRRT 患者人数按 DataCenter.VI_ICU_ZYYZ 已执行医嘱（名称见 docs/WORKLOAD_BUSINESS_RULES.md）。
 */
@Slf4j
@Service
public class WorkloadService {

    private static final ZoneId HOSPITAL_ZONE = ZoneId.of("Asia/Shanghai");
    static final String UNGROUPED = "未分组";
    /** 缺少可判定的历史医疗组归属时使用（CRRT） */
    static final String UNASSIGNED = "未归属医疗组";
    private static final DateTimeFormatter OUT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 五类目标医嘱关键字（已执行） */
    private static final String ORDER_NAME_FILTER =
            "深静脉穿刺置管术|气管插管|纤支镜|支气管镜|纤维支气管镜|气管切开|连续性肾脏替代治疗费";

    private static final Pattern DEEP = Pattern.compile("深静脉穿刺置管术");
    private static final Pattern DEEP_EXCLUDE = Pattern.compile("护理|换药|拔除|拔出|用】|超声|停\\*");

    private static final Pattern INTUBATION_INCLUDE = Pattern.compile(
            "气管插管术|新生儿气管插管术|特殊方法气管插管术|吸痰式气管插管|气管插管\\s*\\d");
    private static final Pattern INTUBATION_EXCLUDE = Pattern.compile(
            "护理|去除|拔除|拔管|祛除|禁止|换气管切开|用】|停\\*");

    /** 纤支镜：操作类医嘱 + 两类费用（同次合并见按日去重） */
    private static final Pattern BRONCH_INCLUDE = Pattern.compile(
            "经纤支镜|纤支镜检查|纤维支气管镜检查|支气管镜治疗费|支气管肺泡灌洗费|支气管镜检查费");
    private static final Pattern BRONCH_EXCLUDE = Pattern.compile(
            "增加一个.*加收|细胞学检查|用】|护理|吸痰瓶|吸痰管|停\\*");

    private static final Pattern TRACH_INCLUDE = Pattern.compile(
            "气管切开术|暂时性气管切开|气管切开费|气管插管换气管切开");
    private static final Pattern TRACH_EXCLUDE = Pattern.compile(
            "护理|更换|备床|备包|后使用|内导管|浸泡消毒|拔除|专用罩|套管|套件|附件|停\\*");

    private static final Pattern CRRT = Pattern.compile("连续性肾脏替代治疗费");

    private static final Set<String> INVALID_STATUS = Set.of("invalid", "invaild");

    private final MongoTemplate mongoTemplate;
    private final ObjectProvider<MongoTemplate> centerProvider;
    private final DepartmentGroupMappingService groupMappingService;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection;

    @Value("${workload.center.zyyz-collection:VI_ICU_ZYYZ}")
    private String zyyzCollection;

    @Value("${workload.max-pids:50000}")
    private int maxPids;

    public WorkloadService(MongoTemplate mongoTemplate,
                           @Qualifier("centerMongoTemplate") ObjectProvider<MongoTemplate> centerProvider,
                           DepartmentGroupMappingService groupMappingService) {
        this.mongoTemplate = mongoTemplate;
        this.centerProvider = centerProvider;
        this.groupMappingService = groupMappingService;
    }

    public MedicalGroupWorkloadResponse load(String deptCode, String startTime, String endTime) {
        MedicalGroupWorkloadResponse response = new MedicalGroupWorkloadResponse();
        String dept;
        try {
            dept = normalizeDept(deptCode);
        } catch (IllegalArgumentException ex) {
            response.setSuccess(false);
            response.setError(ex.getMessage());
            return response;
        }
        response.setDeptCode(dept);

        Date from;
        Date to;
        try {
            from = parseTime(startTime);
            to = parseTime(endTime);
        } catch (IllegalArgumentException ex) {
            response.setSuccess(false);
            response.setError(ex.getMessage());
            return response;
        }
        if (!to.after(from)) {
            response.setSuccess(false);
            response.setError("endTime 必须晚于 startTime");
            return response;
        }
        response.setStartTime(OUT_FMT.format(from.toInstant().atZone(HOSPITAL_ZONE)));
        response.setEndTime(OUT_FMT.format(to.toInstant().atZone(HOSPITAL_ZONE)));

        List<String> qualityNotes = response.getQualityNotes();

        Map<String, Integer> admitByGroup = countByGroup(loadEventDocs(
                dept, from, to, "admission", qualityNotes));
        Map<String, Integer> transferByGroup = countByGroup(loadEventDocs(
                dept, from, to, "transfer", qualityNotes));
        Map<String, Integer> dischargeByGroup = countByGroup(loadEventDocs(
                dept, from, to, "discharge", qualityNotes));

        Map<String, String> pidToPrimaryGroup = loadPidGroupMap(dept);
        Map<String, Set<String>> pidToAllGroups = loadPidAllGroups(dept);
        Set<String> deptHisPids = loadDeptHisPids(dept, qualityNotes);

        Map<String, Map<String, Integer>> opByGroup = new HashMap<>();
        if (!deptHisPids.isEmpty()) {
            loadOperationCounts(deptHisPids, pidToPrimaryGroup, pidToAllGroups, from, to, opByGroup, qualityNotes);
        } else {
            qualityNotes.add("本科室无可关联 hisPid，操作/CRRT 为 0");
        }

        Map<String, MedicalGroupWorkloadRow> rows = new LinkedHashMap<>();
        accumulate(rows, admitByGroup, (c, n) -> c.setAdmissionCount(c.getAdmissionCount() + n));
        accumulate(rows, transferByGroup, (c, n) -> c.setTransferCount(c.getTransferCount() + n));
        accumulate(rows, dischargeByGroup, (c, n) -> c.setDischargeCount(c.getDischargeCount() + n));
        for (Map.Entry<String, Map<String, Integer>> e : opByGroup.entrySet()) {
            MedicalGroupWorkloadRow row = rows.computeIfAbsent(e.getKey(), WorkloadService::newRow);
            Map<String, Integer> m = e.getValue();
            WorkloadCounts c = row.getCounts();
            c.setDeepVenousPunctureCount(c.getDeepVenousPunctureCount() + m.getOrDefault("deep", 0));
            c.setIntubationCount(c.getIntubationCount() + m.getOrDefault("intubation", 0));
            c.setBronchoscopyCount(c.getBronchoscopyCount() + m.getOrDefault("bronchoscopy", 0));
            c.setTracheotomyCount(c.getTracheotomyCount() + m.getOrDefault("tracheotomy", 0));
            c.setCrrtPatientCount(c.getCrrtPatientCount() + m.getOrDefault("crrtPatients", 0));
        }

        Map<String, String> aliases = safeAliases(dept);
        Map<String, MedicalGroupWorkloadRow> displayRows = new LinkedHashMap<>();
        for (MedicalGroupWorkloadRow row : rows.values()) {
            String source = row.getGroupName();
            String display = aliases.getOrDefault(source, source);
            MedicalGroupWorkloadRow target = displayRows.computeIfAbsent(display, k -> {
                MedicalGroupWorkloadRow r = new MedicalGroupWorkloadRow();
                r.setGroupName(k);
                r.setGroupCode(k);
                return r;
            });
            target.getCounts().add(row.getCounts());
        }
        List<MedicalGroupWorkloadRow> sorted = displayRows.values().stream()
                .sorted(WorkloadService::compareGroups)
                .collect(Collectors.toList());

        WorkloadCounts summary = new WorkloadCounts();
        for (MedicalGroupWorkloadRow row : sorted) {
            summary.add(row.getCounts());
        }
        response.setGroups(sorted);
        response.setSummary(summary);
        response.setSuccess(true);
        return response;
    }

    private List<Document> loadEventDocs(String dept, Date from, Date to, String mode, List<String> notes) {
        Criteria criteria;
        if ("admission".equals(mode)) {
            criteria = Criteria.where("deptCode").is(dept)
                    .and("status").nin(INVALID_STATUS)
                    .and("icuAdmissionTime").gte(from).lt(to);
        } else if ("transfer".equals(mode)) {
            criteria = Criteria.where("deptCode").is(dept)
                    .and("status").is("discharged")
                    .and("dischargedType").regex("转")
                    .andOperator(new Criteria().orOperator(
                            Criteria.where("icuDischargeTime").gte(from).lt(to),
                            Criteria.where("dischargeTime").gte(from).lt(to)
                    ));
        } else {
            criteria = new Criteria().andOperator(
                    Criteria.where("deptCode").is(dept),
                    Criteria.where("status").is("discharged"),
                    new Criteria().orOperator(
                            Criteria.where("dischargedType").exists(false),
                            Criteria.where("dischargedType").is(null),
                            Criteria.where("dischargedType").not().regex("转")
                    ),
                    new Criteria().orOperator(
                            Criteria.where("icuDischargeTime").gte(from).lt(to),
                            Criteria.where("dischargeTime").gte(from).lt(to)
                    ));
        }
        List<Document> docs = mongoTemplate.find(new Query(criteria), Document.class, patientCollection);
        List<Document> accepted = new ArrayList<>();
        for (Document doc : docs) {
            if ("admission".equals(mode)) {
                accepted.add(doc);
                continue;
            }
            String type = doc.getString("dischargedType");
            if ("discharge".equals(mode) && type != null && type.contains("转")) {
                continue;
            }
            if ("transfer".equals(mode) && (type == null || !type.contains("转"))) {
                continue;
            }
            Date t = firstDate(doc, "icuDischargeTime", "dischargeTime");
            if (t != null && !t.before(from) && t.before(to)) {
                accepted.add(doc);
            }
        }
        String label = switch (mode) {
            case "admission" -> "收治";
            case "transfer" -> "转出";
            default -> "出院";
        };
        notes.add(label + "事件文档数=" + accepted.size() + "（时间左闭右开）");
        return accepted;
    }

    private static Map<String, Integer> countByGroup(List<Document> docs) {
        Map<String, Integer> byGroup = new HashMap<>();
        for (Document doc : docs) {
            byGroup.merge(groupOf(doc), 1, Integer::sum);
        }
        return byGroup;
    }

    private static MedicalGroupWorkloadRow newRow(String group) {
        MedicalGroupWorkloadRow row = new MedicalGroupWorkloadRow();
        row.setGroupName(group);
        row.setGroupCode(group);
        return row;
    }

    @FunctionalInterface
    private interface CountSetter {
        void set(WorkloadCounts counts, int value);
    }

    private static void accumulate(Map<String, MedicalGroupWorkloadRow> rows,
                                   Map<String, Integer> byGroup,
                                   CountSetter setter) {
        for (Map.Entry<String, Integer> e : byGroup.entrySet()) {
            MedicalGroupWorkloadRow row = rows.computeIfAbsent(e.getKey(), WorkloadService::newRow);
            setter.set(row.getCounts(), e.getValue());
        }
    }

    private Set<String> loadDeptHisPids(String dept, List<String> notes) {
        Criteria criteria = Criteria.where("deptCode").is(dept)
                .and("status").nin(INVALID_STATUS)
                .and("hisPid").nin(null, "");
        Query q = new Query(criteria);
        q.fields().include("hisPid");
        List<Document> docs = mongoTemplate.find(q, Document.class, patientCollection);
        Set<String> pids = new HashSet<>();
        for (Document doc : docs) {
            String pid = doc.getString("hisPid");
            if (pid != null && !pid.trim().isEmpty()) {
                pids.add(pid.trim());
            }
        }
        if (pids.size() > maxPids) {
            notes.add("hisPid 数量超过上限 " + maxPids + "，操作/CRRT 可能不完整");
        }
        notes.add("关联用 hisPid 数=" + pids.size());
        return pids;
    }

    private Map<String, String> loadPidGroupMap(String dept) {
        Map<String, String> map = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : loadPidAllGroups(dept).entrySet()) {
            map.put(e.getKey(), resolveOperationGroup(e.getValue()));
        }
        return map;
    }

    /** 四类操作归属：优先唯一非空组，否则未分组（不做未归属，未归属仅 CRRT 用） */
    static String resolveOperationGroup(Collection<String> groups) {
        Set<String> distinct = new HashSet<>();
        if (groups != null) {
            for (String g : groups) {
                if (g != null && !g.trim().isEmpty() && !UNGROUPED.equals(g.trim())) {
                    distinct.add(g.trim());
                }
            }
        }
        if (distinct.isEmpty()) {
            return UNGROUPED;
        }
        // 多组时取字典序最小的稳定组，避免随机；操作不按未归属拆分
        return distinct.stream().sorted().findFirst().orElse(UNGROUPED);
    }

    private Map<String, Set<String>> loadPidAllGroups(String dept) {
        Criteria criteria = Criteria.where("deptCode").is(dept)
                .and("status").nin(INVALID_STATUS);
        Query q = new Query(criteria);
        q.fields().include("hisPid").include("medicalGroup");
        List<Document> docs = mongoTemplate.find(q, Document.class, patientCollection);
        Map<String, Set<String>> map = new HashMap<>();
        for (Document doc : docs) {
            String pid = doc.getString("hisPid");
            if (pid == null || pid.trim().isEmpty()) {
                continue;
            }
            String g = groupOf(doc);
            map.computeIfAbsent(pid.trim(), k -> new HashSet<>()).add(g);
        }
        return map;
    }

    /**
     * CRRT 患者归属医疗组：
     * - 空组 → 未分组
     * - 唯一非空组 → 该组
     * - 多个不同组（无法判定治疗当时组）→ 未归属医疗组
     */
    static String resolveCrrtGroup(Collection<String> groups) {
        Set<String> distinct = new HashSet<>();
        if (groups != null) {
            for (String g : groups) {
                if (g != null && !g.trim().isEmpty() && !UNGROUPED.equals(g.trim())) {
                    distinct.add(g.trim());
                }
            }
        }
        if (distinct.isEmpty()) {
            return UNGROUPED;
        }
        if (distinct.size() == 1) {
            return distinct.iterator().next();
        }
        return UNASSIGNED;
    }

    /**
     * 四类操作=已执行有效操作医嘱按 orderID 去重计次；
     * 纤支镜：操作+治疗费/灌洗费等，按 hisPid+本地日期 合并同次，避免两费重复；
     * CRRT：连续性肾脏替代治疗费，按 hisPid 去重为患者人数，再归入唯一医疗组。
     */
    private void loadOperationCounts(Set<String> hisPids,
                                     Map<String, String> pidToPrimaryGroup,
                                     Map<String, Set<String>> pidToAllGroups,
                                     Date from,
                                     Date to,
                                     Map<String, Map<String, Integer>> opByGroup,
                                     List<String> qualityNotes) {
        MongoTemplate center = centerProvider.getIfAvailable();
        if (center == null) {
            qualityNotes.add("DataCenter 数据源未配置（mongo.center.database 为空），操作/CRRT 不可用");
            return;
        }
        List<String> pidList = new ArrayList<>(hisPids);
        int batchSize = 2000;
        Set<String> seenOrderKeys = new HashSet<>();
        Set<String> bronchDayKeys = new HashSet<>();
        Set<String> crrtPids = new HashSet<>();
        int unassignedCrrt = 0;

        for (int i = 0; i < pidList.size(); i += batchSize) {
            List<String> batch = pidList.subList(i, Math.min(i + batchSize, pidList.size()));
            Criteria criteria = Criteria.where("pid").in(batch)
                    .and("status").is("已执行")
                    .and("orderTime").gte(from).lt(to)
                    .and("orderName").regex(ORDER_NAME_FILTER);
            Query q = new Query(criteria);
            q.fields().include("pid").include("orderName").include("orderID").include("orderTime").include("_id");
            List<Document> orders = center.find(q, Document.class, zyyzCollection);
            for (Document order : orders) {
                String name = order.getString("orderName");
                if (name == null) {
                    continue;
                }
                String pid = order.getString("pid");
                if (pid == null || pid.trim().isEmpty()) {
                    continue;
                }
                pid = pid.trim();
                if (!hisPids.contains(pid)) {
                    continue;
                }
                String group = pidToPrimaryGroup.get(pid);
                if (group == null) {
                    group = UNGROUPED;
                }

                if (CRRT.matcher(name).find()) {
                    crrtPids.add(pid);
                    continue;
                }

                String category = classifyOperation(name);
                if (category == null) {
                    continue;
                }

                if ("bronchoscopy".equals(category)) {
                    String dayKey = pid + "|" + bronchDayKey(order.get("orderTime"), order);
                    if (bronchDayKeys.add(dayKey)) {
                        opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                                .merge("bronchoscopy", 1, Integer::sum);
                    }
                    continue;
                }

                String orderKey = order.getString("orderID");
                if (orderKey == null || orderKey.isBlank()) {
                    orderKey = String.valueOf(order.get("_id"));
                }
                if (!seenOrderKeys.add(category + "|" + orderKey)) {
                    continue;
                }
                opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                        .merge(category, 1, Integer::sum);
            }
        }

        for (String pid : crrtPids) {
            Set<String> all = pidToAllGroups.get(pid);
            String group = resolveCrrtGroup(all);
            if (UNASSIGNED.equals(group)) {
                unassignedCrrt++;
            }
            opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                    .merge("crrtPatients", 1, Integer::sum);
        }

        qualityNotes.add("四类操作=已执行有效操作医嘱次数（orderID 去重）；纤支镜同患者同日合并；CRRT=患者人数按 hisPid 去重");
        if (unassignedCrrt > 0) {
            qualityNotes.add("CRRT 有 " + unassignedCrrt + " 名患者存在多个医疗组且无法判定治疗当时归属，已计入未归属医疗组");
        }
        if (crrtPids.size() > 0) {
            int crrtSum = opByGroup.values().stream().mapToInt(m -> m.getOrDefault("crrtPatients", 0)).sum();
            if (crrtSum != crrtPids.size()) {
                log.warn("CRRT 组内人数合计 {} 与去重患者 {} 不一致", crrtSum, crrtPids.size());
            }
        }
    }

    private static String bronchDayKey(Object orderTime, Document order) {
        if (orderTime instanceof Date) {
            Date d = (Date) orderTime;
            LocalDateTime ldt = LocalDateTime.ofInstant(d.toInstant(), HOSPITAL_ZONE);
            return ldt.toLocalDate().toString();
        }
        return String.valueOf(order.get("_id"));
    }

    /** 四类操作分类；CRRT 在上层单独处理；返回 null 表示不计 */
    static String classifyOperation(String orderName) {
        String n = orderName.trim();
        if (CRRT.matcher(n).find()) {
            return "crrt";
        }
        if (DEEP.matcher(n).find() && !DEEP_EXCLUDE.matcher(n).find()) {
            return "deep";
        }
        if (TRACH_INCLUDE.matcher(n).find() && !TRACH_EXCLUDE.matcher(n).find()) {
            return "tracheotomy";
        }
        if (INTUBATION_INCLUDE.matcher(n).find() && !INTUBATION_EXCLUDE.matcher(n).find()) {
            return "intubation";
        }
        if (BRONCH_INCLUDE.matcher(n).find() && !BRONCH_EXCLUDE.matcher(n).find()) {
            return "bronchoscopy";
        }
        return null;
    }

    /** 兼容测试别名 */
    static String classify(String orderName) {
        return classifyOperation(orderName);
    }

    private Map<String, String> safeAliases(String dept) {
        try {
            return groupMappingService.mapping(dept);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    static int compareGroups(MedicalGroupWorkloadRow a, MedicalGroupWorkloadRow b) {
        int wa = groupWeight(a.getGroupName());
        int wb = groupWeight(b.getGroupName());
        if (wa != wb) {
            return Integer.compare(wa, wb);
        }
        return a.getGroupName().compareTo(b.getGroupName());
    }

    static int groupWeight(String name) {
        if (name == null || name.isBlank()) {
            return 900000;
        }
        if (UNGROUPED.equals(name)) {
            return 800000;
        }
        if (UNASSIGNED.equals(name)) {
            return 790000;
        }
        Integer cn = chineseNumeralIndex(name);
        if (cn != null) {
            return cn;
        }
        return 100000;
    }

    static Integer chineseNumeralIndex(String name) {
        String t = name.trim();
        if (!t.endsWith("组") || t.length() > 4) {
            return null;
        }
        String head = t.substring(0, t.length() - 1);
        Map<String, Integer> map = Map.ofEntries(
                Map.entry("一", 1), Map.entry("二", 2), Map.entry("三", 3),
                Map.entry("四", 4), Map.entry("五", 5), Map.entry("六", 6),
                Map.entry("七", 7), Map.entry("八", 8), Map.entry("九", 9),
                Map.entry("十", 10));
        if (map.containsKey(head)) {
            return map.get(head);
        }
        if (head.matches("\\d+")) {
            return Integer.parseInt(head);
        }
        return null;
    }

    private static String groupOf(Document doc) {
        String g = doc.getString("medicalGroup");
        if (g == null || g.trim().isEmpty()) {
            return UNGROUPED;
        }
        return g.trim();
    }

    private static Date firstDate(Document doc, String... fields) {
        for (String f : fields) {
            Object v = doc.get(f);
            if (v instanceof Date) {
                return (Date) v;
            }
        }
        return null;
    }

    static Date parseTime(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("startTime/endTime 不能为空");
        }
        String s = raw.trim();
        try {
            if (s.endsWith("Z") || s.contains("+")) {
                return Date.from(Instant.parse(s.endsWith("Z") || s.contains("T") ? s : s.replace(" ", "T")));
            }
            String normalized = s.replace(' ', 'T');
            if (normalized.length() == 10) {
                normalized = normalized + "T00:00:00";
            }
            if (normalized.length() == 16) {
                normalized = normalized + ":00";
            }
            return Date.from(LocalDateTime.parse(normalized).atZone(HOSPITAL_ZONE).toInstant());
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("时间格式无效：" + raw + "（支持 yyyy-MM-dd HH:mm:ss 或 ISO-8601）");
        }
    }

    private static String normalizeDept(String deptCode) {
        if (deptCode == null || deptCode.trim().isEmpty()) {
            throw new IllegalArgumentException("deptCode 不能为空");
        }
        String d = deptCode.trim();
        if (d.length() > 128 || d.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("deptCode 无效");
        }
        return d;
    }

    /** 包内可见：CRRT 患者去重计数（验收用）——输入患者 id 列表，输出人数 */
    static int countUniquePatients(Collection<String> patientIds) {
        if (patientIds == null || patientIds.isEmpty()) {
            return 0;
        }
        Set<String> set = new HashSet<>();
        for (String id : patientIds) {
            if (id != null && !id.isBlank()) {
                set.add(id.trim());
            }
        }
        return set.size();
    }
}
