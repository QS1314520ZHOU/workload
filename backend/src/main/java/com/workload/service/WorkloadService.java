package com.workload.service;

import com.workload.model.workload.MedicalGroupWorkloadResponse;
import com.workload.model.workload.MedicalGroupWorkloadRow;
import com.workload.model.workload.WorkloadCounts;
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
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 医疗组工作量（V2 历史归属）：
 * 事件时间 → 责任医生 bedDoctorId/orderDoctorID → medicalGroupAssignments → 医疗组名称历史。
 * 收治/转出/出院：SmartCare.patient；操作/CRRT：DataCenter.VI_ICU_ZYYZ（口径同 V1）。
 */
@Slf4j
@Service
public class WorkloadService {

    private static final ZoneId HOSPITAL_ZONE = ZoneId.of("Asia/Shanghai");
    static final String UNGROUPED = MedicalGroupOrgService.UNGROUPED;
    static final String UNASSIGNED = MedicalGroupOrgService.UNASSIGNED;
    private static final DateTimeFormatter OUT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private static final String ORDER_NAME_FILTER =
            "深静脉穿刺置管术|气管插管|纤支镜|支气管镜|纤维支气管镜|气管切开|连续性肾脏替代治疗费";

    private static final Pattern DEEP = Pattern.compile("深静脉穿刺置管术");
    private static final Pattern DEEP_EXCLUDE = Pattern.compile("护理|换药|拔除|拔出|用】|超声|停\\*");
    private static final Pattern INTUBATION_INCLUDE = Pattern.compile(
            "气管插管术|新生儿气管插管术|特殊方法气管插管术|吸痰式气管插管|气管插管\\s*\\d");
    private static final Pattern INTUBATION_EXCLUDE = Pattern.compile(
            "护理|去除|拔除|拔管|祛除|禁止|换气管切开|用】|停\\*");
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
    private final MedicalGroupOrgService orgService;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection;

    @Value("${workload.center.zyyz-collection:VI_ICU_ZYYZ}")
    private String zyyzCollection;

    @Value("${workload.max-pids:50000}")
    private int maxPids;

    public WorkloadService(MongoTemplate mongoTemplate,
                           @Qualifier("centerMongoTemplate") ObjectProvider<MongoTemplate> centerProvider,
                           DepartmentGroupMappingService groupMappingService,
                           MedicalGroupOrgService orgService) {
        this.mongoTemplate = mongoTemplate;
        this.centerProvider = centerProvider;
        this.groupMappingService = groupMappingService;
        this.orgService = orgService;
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
        response.setDeptName(resolveDeptName(dept));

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

        // ---- 患者事件：优先历史归属，否则用患者医疗组字段分组 ----
        Map<String, Integer> admitByGroup = new HashMap<>();
        Map<String, Integer> transferByGroup = new HashMap<>();
        Map<String, Integer> dischargeByGroup = new HashMap<>();
        for (Document doc : loadEventDocs(dept, from, to, "admission", qualityNotes)) {
            admitByGroup.merge(resolvePatientGroup(doc, firstDate(doc, "icuAdmissionTime")), 1, Integer::sum);
        }
        for (Document doc : loadEventDocs(dept, from, to, "transfer", qualityNotes)) {
            transferByGroup.merge(resolvePatientGroup(doc, firstDate(doc, "icuDischargeTime", "dischargeTime")), 1, Integer::sum);
        }
        for (Document doc : loadEventDocs(dept, from, to, "discharge", qualityNotes)) {
            dischargeByGroup.merge(resolvePatientGroup(doc, firstDate(doc, "icuDischargeTime", "dischargeTime")), 1, Integer::sum);
        }

        // ---- 操作与 CRRT ----
        Set<String> deptHisPids = loadDeptHisPids(dept, qualityNotes);
        Map<String, Map<String, Integer>> opByGroup = new HashMap<>();
        if (!deptHisPids.isEmpty()) {
            loadOperationCounts(dept, deptHisPids, from, to, opByGroup, qualityNotes);
        } else {
            qualityNotes.add("本科室无可关联患者，操作/CRRT 为 0");
        }

        // ---- 聚合行（按 groupCode+名称；名称用事件期已解析的显示名）----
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

        // 显示名映射（patientCardGroupMappings）仅转换展示，不改变归属键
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
        // CRRT 合计校验
        int crrtSum = sorted.stream().mapToInt(r -> r.getCounts().getCrrtPatientCount()).sum();
        if (crrtSum != summary.getCrrtPatientCount()) {
            qualityNotes.add("CRRT 组内合计与 summary 不一致，请检查归属配置");
        }
        response.setGroups(sorted);
        response.setSummary(summary);
        response.setSuccess(true);
        return response;
    }

    /**
     * 单个医疗组明细。
     * metric：admission|transfer|discharge|deep|intubation|bronchoscopy|tracheotomy|crrt|all（默认 all）
     * 每种指标只返回对应明细，避免全部混在一起。
     */
    public Map<String, Object> loadGroupDetail(String deptCode, String startTime, String endTime,
                                               String groupName, String metric) {
        String dept = normalizeDept(deptCode);
        Date from = parseTime(startTime);
        Date to = parseTime(endTime);
        if (!to.after(from)) throw new IllegalArgumentException("endTime 必须晚于 startTime");
        if (groupName == null || groupName.isBlank()) throw new IllegalArgumentException("groupName 不能为空");
        String target = groupName.trim();
        String m = (metric == null || metric.isBlank()) ? "all" : metric.trim().toLowerCase(Locale.ROOT);

        boolean wantAdmission = "all".equals(m) || "admission".equals(m);
        boolean wantTransfer = "all".equals(m) || "transfer".equals(m);
        boolean wantDischarge = "all".equals(m) || "discharge".equals(m);
        boolean wantOp = "all".equals(m) || Set.of("deep", "intubation", "bronchoscopy", "tracheotomy").contains(m);
        boolean wantCrrt = "all".equals(m) || "crrt".equals(m);
        if (!wantAdmission && !wantTransfer && !wantDischarge && !wantOp && !wantCrrt) {
            throw new IllegalArgumentException("未知 metric：" + metric);
        }

        Map<String, String> aliases = safeAliases(dept);
        List<String> quality = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        List<Map<String, Object>> admissions = new ArrayList<>();
        List<Map<String, Object>> transfers = new ArrayList<>();
        List<Map<String, Object>> discharges = new ArrayList<>();
        if (wantAdmission) {
            for (Document doc : loadEventDocs(dept, from, to, "admission", notes)) {
                String g = displayGroup(resolvePatientGroup(doc, firstDate(doc, "icuAdmissionTime")), aliases);
                if (!target.equals(g)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "admission");
                item.put("name", doc.getString("name"));
                item.put("hisPid", doc.getString("hisPid"));
                item.put("mrn", doc.getString("mrn"));
                item.put("hisBed", doc.getString("hisBed"));
                item.put("bedDoctor", doc.getString("bedDoctor"));
                item.put("medicalGroupRaw", doc.getString("medicalGroup"));
                item.put("eventTime", fmtDate(firstDate(doc, "icuAdmissionTime")));
                admissions.add(item);
            }
        }
        if (wantTransfer) {
            for (Document doc : loadEventDocs(dept, from, to, "transfer", notes)) {
                String g = displayGroup(resolvePatientGroup(doc, firstDate(doc, "icuDischargeTime", "dischargeTime")), aliases);
                if (!target.equals(g)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "transfer");
                item.put("name", doc.getString("name"));
                item.put("hisPid", doc.getString("hisPid"));
                item.put("mrn", doc.getString("mrn"));
                item.put("hisBed", doc.getString("hisBed"));
                item.put("bedDoctor", doc.getString("bedDoctor"));
                item.put("dischargedType", doc.getString("dischargedType"));
                item.put("dischargedDepartment", doc.getString("dischargedDepartment"));
                item.put("eventTime", fmtDate(firstDate(doc, "icuDischargeTime", "dischargeTime")));
                transfers.add(item);
            }
        }
        if (wantDischarge) {
            for (Document doc : loadEventDocs(dept, from, to, "discharge", notes)) {
                String g = displayGroup(resolvePatientGroup(doc, firstDate(doc, "icuDischargeTime", "dischargeTime")), aliases);
                if (!target.equals(g)) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", "discharge");
                item.put("name", doc.getString("name"));
                item.put("hisPid", doc.getString("hisPid"));
                item.put("mrn", doc.getString("mrn"));
                item.put("hisBed", doc.getString("hisBed"));
                item.put("bedDoctor", doc.getString("bedDoctor"));
                item.put("dischargedType", doc.getString("dischargedType"));
                item.put("eventTime", fmtDate(firstDate(doc, "icuDischargeTime", "dischargeTime")));
                discharges.add(item);
            }
        }

        List<Map<String, Object>> operations = new ArrayList<>();
        List<Map<String, Object>> crrtPatients = new ArrayList<>();
        if (wantOp || wantCrrt) {
            Set<String> hisPids = loadDeptHisPids(dept, notes);
            // metric=all 时不按类别过滤；needOps 用 wantOp，不能用 opFilter!=null（all 时 filter 为 null）
            String opFilter = wantOp && !"all".equals(m) ? m : null;
            loadOperationDetail(dept, hisPids, from, to, target, aliases,
                    operations, crrtPatients, notes, opFilter, wantOp, wantCrrt);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("deptCode", dept);
        result.put("deptName", resolveDeptName(dept));
        result.put("groupName", target);
        result.put("metric", m);
        result.put("startTime", OUT_FMT.format(from.toInstant().atZone(HOSPITAL_ZONE)));
        result.put("endTime", OUT_FMT.format(to.toInstant().atZone(HOSPITAL_ZONE)));
        if (wantAdmission) result.put("admissions", admissions);
        if (wantTransfer) result.put("transfers", transfers);
        if (wantDischarge) result.put("discharges", discharges);
        if (wantOp) result.put("operations", operations);
        if (wantCrrt) result.put("crrtPatients", crrtPatients);
        Map<String, Object> counts = new LinkedHashMap<>();
        if (wantAdmission) counts.put("admissionCount", admissions.size());
        if (wantTransfer) counts.put("transferCount", transfers.size());
        if (wantDischarge) counts.put("dischargeCount", discharges.size());
        if (wantOp) counts.put("operationCount", operations.size());
        if (wantCrrt) counts.put("crrtPatientCount", crrtPatients.size());
        result.put("counts", counts);
        result.put("qualityNotes", quality);
        result.put("notes", notes);
        return result;
    }

    private String displayGroup(String source, Map<String, String> aliases) {
        if (source == null) return UNGROUPED;
        return aliases.getOrDefault(source, source);
    }

    private static String fmtDate(Date d) {
        if (d == null) return null;
        return OUT_FMT.format(d.toInstant().atZone(HOSPITAL_ZONE));
    }

    private void loadOperationDetail(String dept, Set<String> hisPids, Date from, Date to,
                                     String targetGroup, Map<String, String> aliases,
                                     List<Map<String, Object>> operations,
                                     List<Map<String, Object>> crrtPatients,
                                     List<String> notes,
                                     String opCategoryFilter,
                                     boolean wantOperations,
                                     boolean wantCrrt) {
        MongoTemplate center = centerProvider.getIfAvailable();
        if (center == null) {
            notes.add("医嘱数据源未配置");
            return;
        }
        Map<String, String> pidMedicalGroup = new HashMap<>();
        Query pq = new Query(Criteria.where("deptCode").is(dept)
                .and("status").nin(INVALID_STATUS)
                .and("hisPid").nin(null, ""));
        pq.fields().include("hisPid").include("medicalGroup");
        for (Document d : mongoTemplate.find(pq, Document.class, patientCollection)) {
            String pid = d.getString("hisPid");
            if (pid != null && !pid.trim().isEmpty()) {
                pidMedicalGroup.put(pid.trim(), groupOf(d));
            }
        }

        List<String> pidList = new ArrayList<>(hisPids);
        int batchSize = 2000;
        Set<String> seenOrderKeys = new HashSet<>();
        Set<String> bronchDayKeys = new HashSet<>();
        Map<String, Document> crrtFirstByPid = new HashMap<>();
        boolean needOps = wantOperations;

        for (int i = 0; i < pidList.size(); i += batchSize) {
            List<String> batch = pidList.subList(i, Math.min(i + batchSize, pidList.size()));
            Criteria criteria = Criteria.where("pid").in(batch)
                    .and("status").is("已执行")
                    .and("orderTime").gte(from).lt(to)
                    .and("orderName").regex(ORDER_NAME_FILTER);
            Query q = new Query(criteria);
            q.fields().include("pid").include("orderName").include("orderID")
                    .include("orderTime").include("orderDoctorID").include("orderDoctor").include("_id");
            List<Document> orders = center.find(q, Document.class, zyyzCollection);
            for (Document order : orders) {
                String name = order.getString("orderName");
                if (name == null) continue;
                String pid = order.getString("pid");
                if (pid == null || pid.trim().isEmpty()) continue;
                pid = pid.trim();
                if (!hisPids.contains(pid)) continue;

                Date orderTime = (Date) order.get("orderTime");
                String orderDoctorId = order.getString("orderDoctorID");
                if (orderDoctorId != null) orderDoctorId = orderDoctorId.trim();
                String group = displayGroup(
                        resolveOrderGroup(dept, orderDoctorId, orderTime, pid, pidMedicalGroup), aliases);

                if (wantCrrt && CRRT.matcher(name).find()) {
                    Document prev = crrtFirstByPid.get(pid);
                    if (prev == null || (orderTime != null && (
                            prev.get("orderTime") == null
                                    || orderTime.before((Date) prev.get("orderTime"))))) {
                        crrtFirstByPid.put(pid, order);
                    }
                    continue;
                }
                if (!needOps) continue;
                if (CRRT.matcher(name).find()) continue;

                String category = classifyOperation(name);
                if (category == null) continue;
                if (opCategoryFilter != null && !opCategoryFilter.equals(category)) continue;

                if ("bronchoscopy".equals(category)) {
                    // 与汇总一致：同患者同日先全局占坑，再判断是否本组（避免跨组同日被本组重复计入）
                    String dayKey = pid + "|" + bronchDayKey(orderTime, order);
                    boolean first = bronchDayKeys.add(dayKey);
                    if (first && targetGroup.equals(group)) {
                        operations.add(opDetail(order, category, group));
                    }
                    continue;
                }
                if (!targetGroup.equals(group)) continue;
                String orderKey = order.getString("orderID");
                if (orderKey == null || orderKey.isBlank()) orderKey = String.valueOf(order.get("_id"));
                if (!seenOrderKeys.add(category + "|" + orderKey)) continue;
                operations.add(opDetail(order, category, group));
            }
        }

        if (wantCrrt) {
            for (Map.Entry<String, Document> e : crrtFirstByPid.entrySet()) {
                Document first = e.getValue();
                Date orderTime = (Date) first.get("orderTime");
                String orderDoctorId = first.getString("orderDoctorID");
                String group = displayGroup(resolveOrderGroup(dept,
                        orderDoctorId == null ? null : orderDoctorId.trim(), orderTime, e.getKey(), pidMedicalGroup), aliases);
                if (!targetGroup.equals(group)) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", "crrt");
                m.put("hisPid", e.getKey());
                m.put("eventTime", fmtDate(orderTime));
                m.put("orderName", first.getString("orderName"));
                crrtPatients.add(m);
            }
        }
        operations.sort(Comparator.comparing(m -> String.valueOf(m.get("eventTime")),
                Comparator.nullsLast(Comparator.reverseOrder())));
    }

    private static Map<String, Object> opDetail(Document order, String category, String group) {
        Map<String, Object> m = new LinkedHashMap<>();
        String catLabel = switch (category) {
            case "deep" -> "深静脉穿刺";
            case "intubation" -> "气管插管";
            case "bronchoscopy" -> "纤支镜";
            case "tracheotomy" -> "气管切开";
            default -> category;
        };
        m.put("category", category);
        m.put("categoryLabel", catLabel);
        m.put("orderName", order.getString("orderName"));
        m.put("orderTime", fmtDate((Date) order.get("orderTime")));
        m.put("orderDoctor", order.getString("orderDoctor"));
        m.put("orderDoctorID", order.getString("orderDoctorID"));
        m.put("hisPid", order.getString("pid"));
        m.put("groupName", group);
        return m;
    }

    /**
     * 患者事件医疗组：
     * 1) 若能按 bedDoctorId + 事件时间匹配到历史归属 → 用历史组；
     * 2) 否则回落 patient.medicalGroup（保证按医疗组分组展示）。
     */
    private String resolvePatientGroup(Document doc, Date eventTime) {
        String doctorId = doc.getString("bedDoctorId");
        if (doctorId != null && !doctorId.isBlank() && eventTime != null) {
            Map<String, String> r = orgService.resolveGroupAt(doc.getString("deptCode"), doctorId, eventTime);
            String g = r.get("groupName");
            if (g != null && !g.isBlank() && !UNASSIGNED.equals(g)) {
                return g;
            }
        }
        return groupOf(doc);
    }

    /** 科室名称：department.code → name */
    private String resolveDeptName(String deptCode) {
        try {
            Document d = mongoTemplate.findOne(
                    Query.query(Criteria.where("code").is(deptCode)),
                    Document.class, "department");
            if (d != null) {
                String name = d.getString("name");
                if (name != null && !name.isBlank()) return name;
            }
        } catch (Exception ex) {
            log.debug("resolve dept name failed: {}", ex.getMessage());
        }
        return deptCode;
    }

    /** 科室下拉列表（名称+编码） */
    public List<Map<String, String>> listDepartments() {
        List<Map<String, String>> out = new ArrayList<>();
        try {
            List<Document> docs = mongoTemplate.find(
                    Query.query(Criteria.where("code").ne(null)),
                    Document.class, "department");
            for (Document d : docs) {
                String code = d.getString("code");
                String name = d.getString("name");
                if (code == null || code.isBlank() || "配置时认真选择正确的科室".equals(code)) continue;
                Map<String, String> m = new LinkedHashMap<>();
                m.put("code", code.trim());
                m.put("name", name == null || name.isBlank() ? code : name);
                out.add(m);
            }
        } catch (Exception ex) {
            log.warn("list departments failed: {}", ex.getMessage());
        }
        out.sort(Comparator.comparing(m -> m.getOrDefault("name", "")));
        return out;
    }

    /** 是否存在可验证的事件时责任医生（当前数据源恒为 false） */
    static boolean hasEventTimeResponsibleDoctor() {
        return false;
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
            if ("discharge".equals(mode) && type != null && type.contains("转")) continue;
            if ("transfer".equals(mode) && (type == null || !type.contains("转"))) continue;
            Date t = firstDate(doc, "icuDischargeTime", "dischargeTime");
            if (t != null && !t.before(from) && t.before(to)) accepted.add(doc);
        }
        String label = switch (mode) {
            case "admission" -> "收治";
            case "transfer" -> "转出";
            default -> "出院";
        };
        notes.add(label + "事件文档数=" + accepted.size() + "（时间左闭右开，按事件时责任医生历史归属）");
        return accepted;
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
            if (pid != null && !pid.trim().isEmpty()) pids.add(pid.trim());
        }
        if (pids.size() > maxPids) {
            notes.add("hisPid 数量超过上限 " + maxPids + "，操作/CRRT 可能不完整");
        }
        notes.add("关联用 hisPid 数=" + pids.size());
        return pids;
    }

    /**
     * 四类操作 + CRRT：V1 名称/去重口径不变；
     * 归属改为 orderTime + orderDoctorID 历史归属；CRRT 取窗口内首次事件归属，按 hisPid 去重。
     */
    private void loadOperationCounts(String dept,
                                     Set<String> hisPids,
                                     Date from,
                                     Date to,
                                     Map<String, Map<String, Integer>> opByGroup,
                                     List<String> qualityNotes) {
        MongoTemplate center = centerProvider.getIfAvailable();
        if (center == null) {
            qualityNotes.add("医嘱数据源未配置，操作/CRRT 不可用");
            return;
        }
        // 患者医疗组回落表：hisPid → medicalGroup
        Map<String, String> pidMedicalGroup = new HashMap<>();
        Query pq = new Query(Criteria.where("deptCode").is(dept)
                .and("status").nin(INVALID_STATUS)
                .and("hisPid").nin(null, ""));
        pq.fields().include("hisPid").include("medicalGroup");
        for (Document d : mongoTemplate.find(pq, Document.class, patientCollection)) {
            String pid = d.getString("hisPid");
            if (pid != null && !pid.trim().isEmpty()) {
                pidMedicalGroup.put(pid.trim(), groupOf(d));
            }
        }

        List<String> pidList = new ArrayList<>(hisPids);
        int batchSize = 2000;
        Set<String> seenOrderKeys = new HashSet<>();
        Set<String> bronchDayKeys = new HashSet<>();
        Map<String, Document> crrtFirstByPid = new HashMap<>();

        for (int i = 0; i < pidList.size(); i += batchSize) {
            List<String> batch = pidList.subList(i, Math.min(i + batchSize, pidList.size()));
            Criteria criteria = Criteria.where("pid").in(batch)
                    .and("status").is("已执行")
                    .and("orderTime").gte(from).lt(to)
                    .and("orderName").regex(ORDER_NAME_FILTER);
            Query q = new Query(criteria);
            q.fields().include("pid").include("orderName").include("orderID")
                    .include("orderTime").include("orderDoctorID").include("_id");
            List<Document> orders = center.find(q, Document.class, zyyzCollection);
            for (Document order : orders) {
                String name = order.getString("orderName");
                if (name == null) continue;
                String pid = order.getString("pid");
                if (pid == null || pid.trim().isEmpty()) continue;
                pid = pid.trim();
                if (!hisPids.contains(pid)) continue;

                Date orderTime = (Date) order.get("orderTime");
                String orderDoctorId = order.getString("orderDoctorID");
                if (orderDoctorId != null) orderDoctorId = orderDoctorId.trim();

                if (CRRT.matcher(name).find()) {
                    Document prev = crrtFirstByPid.get(pid);
                    if (prev == null || orderTime != null) {
                        Date prevT = prev == null ? null : (Date) prev.get("orderTime");
                        if (prev == null || (orderTime != null && prevT != null && orderTime.before(prevT))
                                || (orderTime != null && prevT == null)) {
                            crrtFirstByPid.put(pid, order);
                        }
                    }
                    continue;
                }

                String category = classifyOperation(name);
                if (category == null) continue;
                String group = resolveOrderGroup(dept, orderDoctorId, orderTime, pid, pidMedicalGroup);

                if ("bronchoscopy".equals(category)) {
                    String dayKey = pid + "|" + bronchDayKey(orderTime, order);
                    if (bronchDayKeys.add(dayKey)) {
                        opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                                .merge("bronchoscopy", 1, Integer::sum);
                    }
                    continue;
                }
                String orderKey = order.getString("orderID");
                if (orderKey == null || orderKey.isBlank()) orderKey = String.valueOf(order.get("_id"));
                if (!seenOrderKeys.add(category + "|" + orderKey)) continue;
                opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                        .merge(category, 1, Integer::sum);
            }
        }

        // CRRT：首次事件归属 + 患者去重
        for (Map.Entry<String, Document> e : crrtFirstByPid.entrySet()) {
            String pid = e.getKey();
            Document first = e.getValue();
            Date orderTime = (Date) first.get("orderTime");
            String doctorId = first.getString("orderDoctorID");
            String group = resolveOrderGroup(dept, doctorId, orderTime, pid, pidMedicalGroup);
            opByGroup.computeIfAbsent(group, k -> new HashMap<>())
                    .merge("crrtPatients", 1, Math::addExact);
        }

        qualityNotes.add("操作次数=已执行医嘱；CRRT=按患者人数统计；优先历史人员归属，无则按患者医疗组");
    }

    /** 医嘱归属：历史医生归属 → 患者 medicalGroup → 未归属 */
    private String resolveOrderGroup(String dept, String orderDoctorId, Date orderTime,
                                     String pid, Map<String, String> pidMedicalGroup) {
        if (orderDoctorId != null && !orderDoctorId.isBlank() && orderTime != null) {
            Map<String, String> r = orgService.resolveGroupAt(dept, orderDoctorId, orderTime);
            String g = r.get("groupName");
            if (g != null && !g.isBlank() && !UNASSIGNED.equals(g)) {
                return g;
            }
        }
        String fallback = pidMedicalGroup.get(pid);
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        return UNASSIGNED;
    }

    private static String bronchDayKey(Date orderTime, Document order) {
        if (orderTime != null) {
            LocalDateTime ldt = LocalDateTime.ofInstant(orderTime.toInstant(), HOSPITAL_ZONE);
            return ldt.toLocalDate().toString();
        }
        return String.valueOf(order.get("_id"));
    }

    static String classifyOperation(String orderName) {
        String n = orderName.trim();
        if (CRRT.matcher(n).find()) return "crrt";
        if (DEEP.matcher(n).find() && !DEEP_EXCLUDE.matcher(n).find()) return "deep";
        if (TRACH_INCLUDE.matcher(n).find() && !TRACH_EXCLUDE.matcher(n).find()) return "tracheotomy";
        if (INTUBATION_INCLUDE.matcher(n).find() && !INTUBATION_EXCLUDE.matcher(n).find()) return "intubation";
        if (BRONCH_INCLUDE.matcher(n).find() && !BRONCH_EXCLUDE.matcher(n).find()) return "bronchoscopy";
        return null;
    }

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
        if (wa != wb) return Integer.compare(wa, wb);
        return a.getGroupName().compareTo(b.getGroupName());
    }

    static int groupWeight(String name) {
        if (name == null || name.isBlank()) return 900000;
        if (UNGROUPED.equals(name)) return 800000;
        if (UNASSIGNED.equals(name)) return 790000;
        Integer cn = chineseNumeralIndex(name);
        if (cn != null) return cn;
        return 100000;
    }

    static Integer chineseNumeralIndex(String name) {
        String t = name.trim();
        if (!t.endsWith("组") || t.length() > 4) return null;
        String head = t.substring(0, t.length() - 1);
        Map<String, Integer> map = Map.ofEntries(
                Map.entry("一", 1), Map.entry("二", 2), Map.entry("三", 3),
                Map.entry("四", 4), Map.entry("五", 5), Map.entry("六", 6),
                Map.entry("七", 7), Map.entry("八", 8), Map.entry("九", 9),
                Map.entry("十", 10));
        if (map.containsKey(head)) return map.get(head);
        if (head.matches("\\d+")) return Integer.parseInt(head);
        return null;
    }

    private static Date firstDate(Document doc, String... fields) {
        for (String f : fields) {
            Object v = doc.get(f);
            if (v instanceof Date) return (Date) v;
        }
        return null;
    }

    /** 患者医疗组：空 → 未分组 */
    private static String groupOf(Document doc) {
        String g = doc.getString("medicalGroup");
        if (g == null || g.trim().isEmpty()) {
            return UNGROUPED;
        }
        return g.trim();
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
            if (normalized.length() == 10) normalized += "T00:00:00";
            if (normalized.length() == 16) normalized += ":00";
            return Date.from(LocalDateTime.parse(normalized).atZone(HOSPITAL_ZONE).toInstant());
        } catch (DateTimeParseException | IllegalArgumentException ex) {
            throw new IllegalArgumentException("时间格式无效：" + raw);
        }
    }

    private static String normalizeDept(String deptCode) {
        if (deptCode == null || deptCode.trim().isEmpty()) {
            throw new IllegalArgumentException("deptCode 不能为空");
        }
        String d = deptCode.trim();
        if (d.length() > 128 || d.indexOf('\0') >= 0) throw new IllegalArgumentException("deptCode 无效");
        return d;
    }

    static int countUniquePatients(Collection<String> patientIds) {
        if (patientIds == null || patientIds.isEmpty()) return 0;
        Set<String> set = new HashSet<>();
        for (String id : patientIds) {
            if (id != null && !id.isBlank()) set.add(id.trim());
        }
        return set.size();
    }
}
