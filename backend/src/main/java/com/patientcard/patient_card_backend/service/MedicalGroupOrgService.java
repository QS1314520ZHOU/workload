package com.patientcard.patient_card_backend.service;

import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 医疗组组织档案 + 医生历史归属（V2）。
 * 集合：medicalGroups / medicalGroupAssignments / medicalGroupAuditLogs /
 * medicalGroupOpsLocks / medicalGroupRotationOps
 */
@Slf4j
@Service
public class MedicalGroupOrgService {

    public static final String COLL_GROUPS = "medicalGroups";
    public static final String COLL_ASSIGN = "medicalGroupAssignments";
    public static final String COLL_AUDIT = "medicalGroupAuditLogs";
    public static final String COLL_LOCK = "medicalGroupOpsLocks";
    public static final String COLL_ROTATION_OPS = "medicalGroupRotationOps";

    public static final String UNGROUPED = "未分组";
    public static final String UNASSIGNED = "未归属医疗组";

    private static final ZoneId TZ = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");

    /** 锁 TTL / 续期周期 / 单次轮换最长执行时间（可配置；手动 new 时用默认值） */
    @Value("${workload.rotation.lock-ttl-ms:60000}")
    private long lockTtlMs = 60_000L;

    @Value("${workload.rotation.renew-interval-ms:15000}")
    private long renewIntervalMs = 15_000L;

    @Value("${workload.rotation.max-duration-ms:300000}")
    private long maxDurationMs = 300_000L;

    private final MongoTemplate mongo;
    private final DepartmentGroupMappingService displayMapping;
    private final String editKey;

    @Value("${mongo.collections.patient:patient}")
    private String patientCollection;

    /** deptCode -> 缓存的归属索引（简单失效：保存时清空） */
    private final Map<String, AssignmentIndex> assignCache = new ConcurrentHashMap<>();

    public MedicalGroupOrgService(MongoTemplate mongo,
                                  DepartmentGroupMappingService displayMapping,
                                  @Value("${overview.group-mapping.edit-key:}") String editKey) {
        this.mongo = mongo;
        this.displayMapping = displayMapping;
        this.editKey = editKey == null ? "" : editKey.trim();
    }

    /** 启动时扫描遗留未完成轮换（standalone 无事务，需人工/自动恢复） */
    @PostConstruct
    void recoverOnStartup() {
        try {
            Map<String, Object> r = recoverIncompleteRotations("startup-recovery");
            if (r != null && Integer.parseInt(String.valueOf(r.getOrDefault("recovered", 0))) > 0) {
                log.warn("启动恢复遗留轮换: {}", r);
            }
        } catch (Exception ex) {
            log.error("启动扫描遗留轮换失败（不阻断服务）: {}", ex.getMessage());
        }
    }

    // ================= 名称 / 区间工具 =================

    public static boolean overlaps(Date fromA, Date toA, Date fromB, Date toB) {
        Date aTo = toA == null ? new Date(Long.MAX_VALUE) : toA;
        Date bTo = toB == null ? new Date(Long.MAX_VALUE) : toB;
        return fromA.before(bTo) && fromB.before(aTo);
    }

    public static boolean inRange(Date event, Date from, Date to) {
        if (event == null || from == null) return false;
        if (event.before(from)) return false;
        return to == null || event.before(to);
    }

    public static Date parseShanghai(String raw) {
        if (raw == null || raw.trim().isEmpty()) return null;
        String s = raw.trim();
        try {
            if (s.endsWith("Z") || s.contains("+")) {
                return Date.from(Instant.parse(s.contains("T") ? s : s.replace(" ", "T")));
            }
            String n = s.replace(' ', 'T');
            if (n.length() == 10) n += "T00:00:00";
            if (n.length() == 16) n += ":00";
            if (n.length() == 19) n += "+08:00";
            return Date.from(Instant.parse(n));
        } catch (Exception ex) {
            throw new IllegalArgumentException("时间格式无效：" + raw);
        }
    }

    public static String fmt(Date d) {
        if (d == null) return null;
        return FMT.format(d.toInstant().atZone(TZ));
    }

    // ================= 医疗组档案 =================

    public List<Map<String, Object>> listGroups(String dept) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode)),
                Document.class, COLL_GROUPS);
        docs.sort(Comparator.comparing(d -> String.valueOf(d.get("groupCode"))));
        return docs.stream().map(this::groupToMap).collect(Collectors.toList());
    }

    public Map<String, Object> createGroup(String dept, String groupCode, String groupName,
                                           String effectiveFrom, String operator) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        String code = requireCode(groupCode);
        String name = requireName(groupName);
        Date from = parseShanghai(effectiveFrom);
        if (from == null) from = Date.from(Instant.now());
        long now = System.currentTimeMillis();
        Document doc = new Document("deptCode", deptCode)
                .append("groupCode", code)
                .append("nameHistory", List.of(new Document("groupName", name)
                        .append("effectiveFrom", from)
                        .append("effectiveTo", null)))
                .append("status", "active")
                .append("createdAt", new Date(now))
                .append("updatedAt", new Date(now))
                .append("revision", 1L);
        try {
            mongo.insert(doc, COLL_GROUPS);
        } catch (Exception ex) {
            throw new IllegalArgumentException("医疗组编码在该科室已存在或写入失败：" + code);
        }
        audit(deptCode, "CREATE_GROUP", code, operator, "新建医疗组 " + name);
        return groupToMap(doc);
    }

    public Map<String, Object> updateGroup(String id, Long revision, String groupName,
                                           String effectiveFrom, String status, String operator) {
        Document doc = requireGroupById(id);
        String deptCode = doc.getString("deptCode");
        String code = doc.getString("groupCode");
        if (revision == null || revision.longValue() != ((Number) doc.get("revision")).longValue()) {
            throw new ConcurrentModificationException("医疗组已被其他人修改，请刷新后重试");
        }
        Date now = new Date();
        Update update = new Update().set("updatedAt", now).inc("revision", 1);
        if (groupName != null && !groupName.isBlank()) {
            String name = requireName(groupName);
            Date from = parseShanghai(effectiveFrom);
            if (from == null) from = now;
            List<Document> history = copyNameHistory(doc);
            boolean sameCurrent = !history.isEmpty()
                    && name.equals(history.get(history.size() - 1).getString("groupName"))
                    && history.get(history.size() - 1).get("effectiveTo") == null;
            if (!sameCurrent) {
                // 结束当前名
                for (Document h : history) {
                    if (h.get("effectiveTo") == null && name.equals(h.getString("groupName"))) {
                        // already this name
                    }
                }
                Date lastFrom = history.isEmpty() ? from : (Date) history.get(history.size() - 1).get("effectiveFrom");
                if (!history.isEmpty() && history.get(history.size() - 1).get("effectiveTo") == null
                        && !name.equals(history.get(history.size() - 1).getString("groupName"))) {
                    // close previous open name at rename effectiveFrom (if after lastFrom)
                    if (!from.before(lastFrom)) {
                        history.get(history.size() - 1).put("effectiveTo", from);
                    }
                }
                history.add(new Document("groupName", name)
                        .append("effectiveFrom", from)
                        .append("effectiveTo", null));
                update.set("nameHistory", history);
            }
        }
        if (status != null) {
            if (!"active".equals(status) && !"disabled".equals(status)) {
                throw new IllegalArgumentException("status 仅支持 active/disabled");
            }
            update.set("status", status);
        }
        Query q = Query.query(Criteria.where("_id").is(id).and("revision").is(revision));
        if (mongo.updateFirst(q, update, COLL_GROUPS).getMatchedCount() == 0) {
            throw new ConcurrentModificationException("医疗组已被其他人修改，请刷新后重试");
        }
        audit(deptCode, "UPDATE_GROUP", code, operator, "更新医疗组 name/status");
        return groupToMap(mongo.findOne(Query.query(Criteria.where("_id").is(id)), Document.class, COLL_GROUPS));
    }

    private List<Document> copyNameHistory(Document doc) {
        List<Document> out = new ArrayList<>();
        Object raw = doc.get("nameHistory");
        if (raw instanceof List<?>) {
            for (Object o : (List<?>) raw) {
                if (o instanceof Document) out.add(new Document((Document) o));
                else if (o instanceof Map<?, ?>) out.add(new Document((Map<String, Object>) o));
            }
        }
        return out;
    }

    private Document requireGroupById(String id) {
        Document doc = mongo.findOne(Query.query(Criteria.where("_id").is(id)), Document.class, COLL_GROUPS);
        if (doc == null) throw new IllegalArgumentException("医疗组不存在");
        return doc;
    }

    private Map<String, Object> groupToMap(Document doc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(doc.get("_id")));
        m.put("deptCode", doc.getString("deptCode"));
        m.put("groupCode", doc.getString("groupCode"));
        m.put("status", doc.getString("status"));
        m.put("revision", ((Number) doc.get("revision")).longValue());
        List<Map<String, Object>> names = new ArrayList<>();
        Object raw = doc.get("nameHistory");
        if (raw instanceof List<?>) {
            for (Object o : (List<?>) raw) {
                if (o instanceof Document) {
                    Document h = (Document) o;
                    Map<String, Object> nm = new LinkedHashMap<>();
                    nm.put("groupName", h.getString("groupName"));
                    nm.put("effectiveFrom", fmt((Date) h.get("effectiveFrom")));
                    nm.put("effectiveTo", fmt((Date) h.get("effectiveTo")));
                    names.add(nm);
                }
            }
        }
        m.put("nameHistory", names);
        m.put("currentName", nameAt(doc, new Date()));
        return m;
    }

    /** 医疗组档案在时刻 T 的显示名 */
    public static String nameAt(Document groupDoc, Date at) {
        List<Document> history = new ArrayList<>();
        Object raw = groupDoc.get("nameHistory");
        if (raw instanceof List<?>) {
            for (Object o : (List<?>) raw) {
                if (o instanceof Document) history.add((Document) o);
            }
        }
        history.sort(Comparator.comparing(d -> {
            Date f = (Date) d.get("effectiveFrom");
            return f == null ? new Date(0) : f;
        }));
        String fallback = null;
        for (Document h : history) {
            Date from = (Date) h.get("effectiveFrom");
            Date to = (Date) h.get("effectiveTo");
            if (from != null && inRange(at, from, to)) {
                return h.getString("groupName");
            }
            if (from != null && !from.after(at)) {
                fallback = h.getString("groupName");
            }
        }
        return fallback != null ? fallback : (history.isEmpty() ? null : history.get(history.size() - 1).getString("groupName"));
    }

    // ================= 人员归属 =================

    public Map<String, Object> listAssignments(String dept) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode)),
                Document.class, COLL_ASSIGN);
        docs.sort(Comparator.comparing(d -> (Date) d.get("effectiveFrom"),
                Comparator.nullsLast(Comparator.reverseOrder())));
        return Map.of(
                "assignments", docs.stream().map(this::assignToMap).collect(Collectors.toList()),
                "groups", listGroups(deptCode)
        );
    }

    public Map<String, Object> history(String dept, String doctorId, String groupCode,
                                       Date from, Date to) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        Criteria c = Criteria.where("deptCode").is(deptCode);
        if (doctorId != null && !doctorId.isBlank()) c = c.and("doctorId").is(doctorId.trim());
        if (groupCode != null && !groupCode.isBlank()) c = c.and("groupCode").is(groupCode.trim());
        if (from != null || to != null) {
            // 区间重叠查询
            Criteria overlap = new Criteria();
            List<Criteria> parts = new ArrayList<>();
            if (to != null) parts.add(Criteria.where("effectiveFrom").lt(to));
            else parts.add(new Criteria());
            if (from != null) parts.add(Criteria.where("effectiveTo").gte(from).orOperator(Criteria.where("effectiveTo").is(null)));
            else parts.add(new Criteria());
            // simpler: effectiveFrom < to && (effectiveTo is null or effectiveTo > from)
            Criteria oc = Criteria.where("deptCode").is(deptCode);
            if (to != null) oc = oc.and("effectiveFrom").lt(to);
            if (from != null) {
                oc = oc.andOperator(new Criteria().orOperator(
                        Criteria.where("effectiveTo").gte(from),
                        Criteria.where("effectiveTo").is(null)));
            }
            if (doctorId != null && !doctorId.isBlank()) oc = oc.and("doctorId").is(doctorId.trim());
            if (groupCode != null && !groupCode.isBlank()) oc = oc.and("groupCode").is(groupCode.trim());
            c = oc;
        }
        List<Document> docs = mongo.find(Query.query(c), Document.class, COLL_ASSIGN);
        docs.sort(Comparator.comparing(d -> (Date) d.get("effectiveFrom"),
                Comparator.nullsLast(Comparator.naturalOrder())));
        return Map.of("items", docs.stream().map(this::assignToMap).collect(Collectors.toList()));
    }

    public Map<String, Object> createAssignment(Map<String, Object> body, String operator) {
        String deptCode = DepartmentGroupMappingService.deptCode(str(body, "deptCode"));
        String doctorId = requireCode(str(body, "doctorId"));
        String doctorName = str(body, "doctorName") == null ? "" : str(body, "doctorName").trim();
        String groupCode = requireCode(str(body, "groupCode"));
        Date from = parseShanghai(str(body, "effectiveFrom"));
        if (from == null) throw new IllegalArgumentException("effectiveFrom 必填");
        Date to = parseShanghai(str(body, "effectiveTo"));
        if (to != null && !to.after(from)) throw new IllegalArgumentException("effectiveTo 必须晚于 effectiveFrom");
        String reason = str(body, "reason");

        assertDoctorExists(deptCode, doctorId, doctorName);
        assertGroupExists(deptCode, groupCode);
        assertNoOverlap(deptCode, doctorId, from, to, null);

        long now = System.currentTimeMillis();
        Document doc = new Document("deptCode", deptCode)
                .append("doctorId", doctorId)
                .append("doctorName", doctorName.isEmpty() ? resolveDoctorName(deptCode, doctorId) : doctorName)
                .append("groupCode", groupCode)
                .append("effectiveFrom", from)
                .append("effectiveTo", to)
                .append("status", to == null ? "active" : "active")
                .append("reason", reason == null ? "" : reason)
                .append("createdAt", new Date(now))
                .append("updatedAt", new Date(now))
                .append("createdBy", operator)
                .append("updatedBy", operator)
                .append("revision", 1L);
        mongo.insert(doc, COLL_ASSIGN);
        assignCache.remove(deptCode);
        audit(deptCode, "CREATE_ASSIGN", doctorId + "@" + groupCode, operator, reason);
        return assignToMap(doc);
    }

    public Map<String, Object> updateAssignment(String id, Long revision, Map<String, Object> body, String operator) {
        Document doc = mongo.findOne(Query.query(Criteria.where("_id").is(id)), Document.class, COLL_ASSIGN);
        if (doc == null) throw new IllegalArgumentException("归属记录不存在");
        if (revision == null || revision.longValue() != ((Number) doc.get("revision")).longValue()) {
            throw new ConcurrentModificationException("归属已被其他人修改，请刷新后重试");
        }
        String deptCode = doc.getString("deptCode");
        String doctorId = doc.getString("doctorId");
        // 已生效区间禁止直接改 groupCode/from；仅允许结束 effectiveTo 或纠错走新记录
        Date now = new Date();
        Update update = new Update().set("updatedAt", now).set("updatedBy", operator).inc("revision", 1);
        if (body.containsKey("effectiveTo")) {
            Date to = parseShanghai(str(body, "effectiveTo"));
            Date from = (Date) doc.get("effectiveFrom");
            if (to != null && !to.after(from)) throw new IllegalArgumentException("effectiveTo 必须晚于 effectiveFrom");
            // 结束时不得与同医生其它记录重叠
            if (to != null) assertNoOverlap(deptCode, doctorId, from, to, id);
            update.set("effectiveTo", to);
            update.set("status", to == null ? "active" : "ended");
        }
        if (body.containsKey("doctorName") && str(body, "doctorName") != null) {
            update.set("doctorName", str(body, "doctorName").trim());
        }
        Query q = Query.query(Criteria.where("_id").is(id).and("revision").is(revision));
        if (mongo.updateFirst(q, update, COLL_ASSIGN).getMatchedCount() == 0) {
            throw new ConcurrentModificationException("归属已被其他人修改，请刷新后重试");
        }
        assignCache.remove(deptCode);
        audit(deptCode, "UPDATE_ASSIGN", doctorId, operator, "更新归属");
        return assignToMap(mongo.findOne(Query.query(Criteria.where("_id").is(id)), Document.class, COLL_ASSIGN));
    }

    /**
     * 批量轮换：全部成功或全部失败。
     * Round3：
     * - 任何写库前生成预览快照；仅 valid=true 才执行
     * - 用预览中的 assignmentId+revision 乐观锁；返回该快照，不重查 before
     * - appendOpLog 失败即中止，不继续业务写
     * - status: pending → applying → applied | rolled_back | failed
     * - operationId = UUID；锁续期；按 rotationId 恢复
     * 说明：MongoDB standalone 无多文档事务，应用层日志回滚 ≠ 事务原子性。
     */
    public Map<String, Object> batchRotation(Map<String, Object> body, String operator) {
        String deptCode = DepartmentGroupMappingService.deptCode(str(body, "deptCode"));
        Date effectiveFrom = parseShanghai(str(body, "effectiveFrom"));
        if (effectiveFrom == null) throw new IllegalArgumentException("effectiveFrom 必填");
        String reason = str(body, "reason") == null ? "" : str(body, "reason");
        Object raw = body.get("rotations");
        if (!(raw instanceof List<?>) || ((List<?>) raw).isEmpty()) {
            throw new IllegalArgumentException("rotations 不能为空");
        }
        List<Map<String, Object>> rotations = new ArrayList<>();
        Set<String> seenDoctors = new HashSet<>();
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) throw new IllegalArgumentException("rotations 格式错误");
            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) o;
            String doctorId = requireCode(str(r, "doctorId"));
            if (!seenDoctors.add(deptCode + "|" + doctorId)) {
                throw new IllegalArgumentException("同一批次存在重复医生：" + doctorId);
            }
            rotations.add(r);
        }
        if (rotations.size() > 200) throw new IllegalArgumentException("单次轮换最多 200 人");

        // ---- 1) 写库前生成完整预览（只读）----
        Map<String, Object> preview = previewFromBody(body);
        if (!Boolean.TRUE.equals(preview.get("valid"))) {
            throw new IllegalArgumentException("预览未通过，禁止提交："
                    + preview.get("errors") + " / " + preview.get("conflicts"));
        }
        // 优先使用调用方预览时返回的 assignmentSnapshots（支持「先预览后提交」防并发）
        List<Map<String, Object>> snapshots;
        if (body.get("assignmentSnapshots") instanceof List && !((List<?>) body.get("assignmentSnapshots")).isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> clientSnaps = (List<Map<String, Object>>) body.get("assignmentSnapshots");
            snapshots = clientSnaps;
        } else {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> serverSnaps =
                    (List<Map<String, Object>>) preview.getOrDefault("assignmentSnapshots", List.of());
            snapshots = serverSnaps;
        }

        String operationId = UUID.randomUUID().toString();
        acquireLock(deptCode, operationId, operator);
        long startMs = System.currentTimeMillis();
        long lastRenewMs = startMs;
        try {
            // ---- 2) 操作日志 pending（失败则不写业务）----
            Document opLog = new Document("_id", operationId)
                    .append("deptCode", deptCode)
                    .append("effectiveFrom", effectiveFrom)
                    .append("reason", reason)
                    .append("status", "pending")
                    .append("rotations", rotations.stream().map(r -> new Document()
                            .append("doctorId", str(r, "doctorId"))
                            .append("fromGroupCode", str(r, "fromGroupCode"))
                            .append("toGroupCode", str(r, "toGroupCode"))
                            .append("doctorName", str(r, "doctorName"))).collect(Collectors.toList()))
                    .append("operator", operator)
                    .append("createdAt", new Date())
                    .append("updatedAt", new Date());
            try {
                mongo.insert(opLog, COLL_ROTATION_OPS);
            } catch (Exception ex) {
                throw new IllegalStateException("轮换操作日志写入失败，已中止：" + ex.getMessage(), ex);
            }
            markOpLogOrFail(operationId, "pending", null);

            // ---- 3) applying：预检 + revision 乐观锁 ----
            markOpLogOrFail(operationId, "applying", null);
            Map<String, Document> currentByDoctor = new LinkedHashMap<>();
            for (Map<String, Object> r : rotations) {
                String doctorId = requireCode(str(r, "doctorId"));
                String toGroup = requireCode(str(r, "toGroupCode"));
                String fromGroup = str(r, "fromGroupCode");
                assertDoctorExists(deptCode, doctorId, str(r, "doctorName"));
                assertGroupExists(deptCode, toGroup);
                if (fromGroup != null && !fromGroup.isBlank()) {
                    assertGroupExists(deptCode, fromGroup.trim());
                }
                Document current = findActiveAssignment(deptCode, doctorId, effectiveFrom);
                currentByDoctor.put(doctorId, current);
                if (current != null) {
                    String curGroup = current.getString("groupCode");
                    if (fromGroup != null && !fromGroup.isBlank() && !fromGroup.trim().equals(curGroup)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 当前组为 " + curGroup
                                + "，与预期原组 " + fromGroup + " 不符");
                    }
                    Date curFrom = (Date) current.get("effectiveFrom");
                    Date curTo = (Date) current.get("effectiveTo");
                    if (curFrom != null && effectiveFrom.before(curFrom)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 新归属生效时间早于当前归属开始时间");
                    }
                    if (curTo != null && !effectiveFrom.before(curTo)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 当前归属已结束，无法在该时间轮换");
                    }
                    assertNoOverlap(deptCode, doctorId, effectiveFrom, null,
                            String.valueOf(current.get("_id")));
                } else {
                    assertNoOverlap(deptCode, doctorId, effectiveFrom, null, null);
                }
                // 预览快照 revision 与当前一致
                Map<String, Object> snap = findSnapshot(snapshots, doctorId);
                if (current != null && snap != null) {
                    Object snapRev = snap.get("revision");
                    Object curRev = current.get("revision");
                    if (snapRev != null && curRev != null
                            && ((Number) snapRev).longValue() != ((Number) curRev).longValue()) {
                        throw new ConcurrentModificationException(
                                "医生 " + doctorId + " 归属已被修改，请重新预览后再提交");
                    }
                }
            }

            // ---- 4) 执行写入（每步续期 + 失败回滚）----
            List<Object> closedIds = new ArrayList<>();
            List<Object> createdIds = new ArrayList<>();
            for (Map<String, Object> r : rotations) {
                if (System.currentTimeMillis() - startMs > maxDurationMs) {
                    throw new IllegalStateException("轮换超过最大执行时间 max-duration-ms，已中止");
                }
                if (System.currentTimeMillis() - lastRenewMs >= renewIntervalMs) {
                    if (!renewLock(deptCode, operationId)) {
                        throw new ConcurrentModificationException("锁续期失败，停止后续写入");
                    }
                    lastRenewMs = System.currentTimeMillis();
                }

                String doctorId = requireCode(str(r, "doctorId"));
                String toGroup = requireCode(str(r, "toGroupCode"));
                String doctorName = str(r, "doctorName");
                Document current = currentByDoctor.get(doctorId);

                if (current != null) {
                    Query q = Query.query(Criteria.where("_id").is(current.get("_id"))
                            .and("revision").is(((Number) current.get("revision")).longValue()));
                    Update u = new Update().set("effectiveTo", effectiveFrom)
                            .set("status", "ended")
                            .set("prevEffectiveTo", current.get("effectiveTo"))
                            .set("prevStatus", current.getString("status"))
                            .set("prevRevision", current.get("revision"))
                            .set("updatedAt", new Date())
                            .set("updatedBy", operator)
                            .set("rotationId", operationId)
                            .inc("revision", 1);
                    if (mongo.updateFirst(q, u, COLL_ASSIGN).getMatchedCount() == 0) {
                        throw new ConcurrentModificationException(
                                "医生 " + doctorId + " 归属并发修改，轮换中止，请重新预览");
                    }
                    closedIds.add(current.get("_id"));
                    // 关键日志失败 → 立即抛出，不继续
                    appendOpLogOrFail(operationId, "closedIds", current.get("_id"));
                }

                // 预生成唯一 ID
                String createdId = UUID.randomUUID().toString();
                Document createdDoc = new Document("_id", createdId)
                        .append("deptCode", deptCode)
                        .append("doctorId", doctorId)
                        .append("doctorName", doctorName == null || doctorName.isBlank()
                                ? resolveDoctorName(deptCode, doctorId) : doctorName.trim())
                        .append("groupCode", toGroup)
                        .append("effectiveFrom", effectiveFrom)
                        .append("effectiveTo", null)
                        .append("status", "active")
                        .append("reason", reason)
                        .append("rotationId", operationId)
                        .append("createdAt", new Date())
                        .append("updatedAt", new Date())
                        .append("createdBy", operator)
                        .append("updatedBy", operator)
                        .append("revision", 1L);
                try {
                    mongo.insert(createdDoc, COLL_ASSIGN);
                } catch (Exception ex) {
                    throw new IllegalStateException("写入新归属失败：" + ex.getMessage(), ex);
                }
                createdIds.add(createdId);
                appendOpLogOrFail(operationId, "createdIds", createdId);
            }

            markOpLogOrFail(operationId, "applied", null);
            assignCache.remove(deptCode);
            audit(deptCode, "BATCH_ROTATION", operationId, operator,
                    reason + " | " + rotations.size() + " doctors @ " + fmt(effectiveFrom));
            // 返回执行前保存的预览快照，不重查
            Map<String, Object> result = new LinkedHashMap<>(preview);
            result.put("success", true);
            result.put("operationId", operationId);
            result.put("rotationId", operationId);
            result.put("closedCount", closedIds.size());
            result.put("createdCount", createdIds.size());
            result.put("preview", preview);
            return result;
        } catch (RuntimeException ex) {
            boolean recovered = rollbackByRotationId(operationId, deptCode, operator, ex);
            if (ex instanceof ConcurrentModificationException || ex instanceof IllegalArgumentException) {
                throw ex;
            }
            throw new IllegalStateException("批量轮换失败" + (recovered ? "并已回滚" : "且回滚不完整，请按 rotationOps 恢复")
                    + "：" + ex.getMessage(), ex);
        } finally {
            releaseLock(deptCode, operationId);
        }
    }

    private static Map<String, Object> findSnapshot(List<Map<String, Object>> snapshots, String doctorId) {
        for (Map<String, Object> s : snapshots) {
            if (doctorId.equals(str(s, "doctorId"))) return s;
        }
        return null;
    }

    /**
     * 按 rotationId 查询实际已关闭/已创建记录并回滚（不依赖 closedIds/createdIds 数组）。
     * @return true 表示已完整恢复
     */
    private boolean rollbackByRotationId(String operationId, String deptCode, String operator, RuntimeException cause) {
        boolean ok = true;
        try {
            // 恢复前若仍有有效锁且非本 op，不介入（本路径在 finally 前，锁应仍属本 op）
            List<Document> closed = mongo.find(Query.query(
                            Criteria.where("rotationId").is(operationId).and("status").is("ended")),
                    Document.class, COLL_ASSIGN);
            for (Document cur : closed) {
                try {
                    Update ru = new Update()
                            .set("effectiveTo", cur.get("prevEffectiveTo"))
                            .set("status", cur.get("prevStatus") == null ? "active" : cur.getString("prevStatus"))
                            .unset("rotationId")
                            .unset("prevEffectiveTo")
                            .unset("prevStatus")
                            .unset("prevRevision")
                            .set("updatedBy", operator)
                            .set("updatedAt", new Date());
                    // 仅当仍是本次 rotation 关闭的
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(cur.get("_id"))
                                    .and("rotationId").is(operationId)),
                            ru, COLL_ASSIGN);
                } catch (Exception e) {
                    ok = false;
                    log.error("回滚关闭区间失败 op={} id={}", operationId, cur.get("_id"), e);
                }
            }
            List<Document> created = mongo.find(Query.query(
                            Criteria.where("rotationId").is(operationId).and("status").is("active")
                                    .and("prevEffectiveTo").exists(false)),
                    Document.class, COLL_ASSIGN);
            // 新建记录特征：有 rotationId 且无 prevStatus（关闭记录才有 prevStatus）
            created = mongo.find(Query.query(
                            Criteria.where("rotationId").is(operationId)),
                    Document.class, COLL_ASSIGN);
            for (Document d : created) {
                if (d.get("prevStatus") != null || d.get("prevEffectiveTo") != null) {
                    continue; // 这是被关闭的旧记录，上面已处理
                }
                try {
                    mongo.remove(Query.query(Criteria.where("_id").is(d.get("_id"))
                            .and("rotationId").is(operationId)), COLL_ASSIGN);
                } catch (Exception e) {
                    ok = false;
                    log.error("回滚删除新纪录失败 op={} id={}", operationId, d.get("_id"), e);
                }
            }
            assignCache.remove(deptCode);
            markOpLog(operationId, ok ? "rolled_back" : "failed",
                    cause == null ? null : cause.getMessage());
            if (!ok) {
                // 人工处理标志
                try {
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(operationId)),
                            new Update().set("manualInterventionRequired", true)
                                    .set("error", cause == null ? "rollback incomplete" : cause.getMessage())
                                    .set("updatedAt", new Date()),
                            COLL_ROTATION_OPS);
                } catch (Exception ignore) {
                    // noop
                }
            }
            audit(deptCode, "BATCH_ROTATION_FAIL", operationId, operator,
                    (ok ? "rolled_back: " : "failed: ") + (cause == null ? "" : cause.getMessage()));
            return ok;
        } catch (Exception ex) {
            log.error("按 rotationId 回滚失败 op={}", operationId, ex);
            markOpLog(operationId, "failed", ex.getMessage());
            return false;
        }
    }

    /** 关键日志写入：失败必须抛出，禁止继续业务写入 */
    private void appendOpLogOrFail(String operationId, String arrayField, Object value) {
        try {
            var res = mongo.updateFirst(Query.query(Criteria.where("_id").is(operationId)),
                    new Update().push(arrayField, value).set("updatedAt", new Date()),
                    COLL_ROTATION_OPS);
            if (res.getMatchedCount() == 0) {
                throw new IllegalStateException("rotationOps 不存在或已删除：" + operationId);
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("操作日志写入失败(" + arrayField + ")，中止轮换：" + ex.getMessage(), ex);
        }
    }

    private void markOpLogOrFail(String operationId, String status, String error) {
        try {
            Update u = new Update().set("status", status).set("updatedAt", new Date());
            if (error != null) u.set("error", error);
            var res = mongo.updateFirst(Query.query(Criteria.where("_id").is(operationId)), u, COLL_ROTATION_OPS);
            if (res.getMatchedCount() == 0) {
                throw new IllegalStateException("rotationOps 状态更新失败：" + operationId);
            }
        } catch (RuntimeException ex) {
            throw new IllegalStateException("操作日志状态写入失败，中止：" + ex.getMessage(), ex);
        }
    }

    private void markOpLog(String operationId, String status, String error) {
        try {
            Update u = new Update().set("status", status).set("updatedAt", new Date());
            if (error != null) u.set("error", error);
            mongo.updateFirst(Query.query(Criteria.where("_id").is(operationId)), u, COLL_ROTATION_OPS);
        } catch (Exception ex) {
            log.error("rotationOps mark {} 失败: {}", status, ex.getMessage());
        }
    }

    /**
     * 扫描遗留 pending/applying 操作并按 rotationId 恢复。
     * 恢复前检查锁：若他方仍持有有效锁则跳过。
     * 重复恢复幂等：已 rolled_back/applied/failed 不再处理。
     */
    public Map<String, Object> recoverIncompleteRotations(String operator) {
        List<Document> ops = mongo.find(Query.query(
                        Criteria.where("status").in("pending", "applying")),
                Document.class, COLL_ROTATION_OPS);
        int recovered = 0;
        int skipped = 0;
        int failed = 0;
        List<String> details = new ArrayList<>();
        for (Document op : ops) {
            String opId = op.getString("_id");
            String dept = op.getString("deptCode");
            // 检查锁：有效锁且非本 op → 不介入
            Document lock = mongo.findOne(Query.query(Criteria.where("_id").is(dept)),
                    Document.class, COLL_LOCK);
            if (lock != null) {
                Date until = (Date) lock.get("lockedUntil");
                boolean held = until == null || until.after(new Date());
                String holder = lock.getString("operationId");
                if (held && holder != null && !holder.equals(opId)) {
                    skipped++;
                    details.add(opId + ": skipped lock held by " + holder);
                    continue;
                }
            }
            // 状态 CAS，防止两个恢复进程同时处理
            var cas = mongo.updateFirst(
                    Query.query(Criteria.where("_id").is(opId).and("status").in("pending", "applying")),
                    new Update().set("status", "recovering").set("updatedAt", new Date()),
                    COLL_ROTATION_OPS);
            if (cas.getMatchedCount() == 0) {
                skipped++;
                details.add(opId + ": skipped already claimed");
                continue;
            }
            try {
                boolean ok = rollbackByRotationId(opId, dept, operator, null);
                if (ok) {
                    recovered++;
                    details.add(opId + ": recovered");
                } else {
                    failed++;
                    details.add(opId + ": recovery failed");
                }
            } catch (Exception ex) {
                failed++;
                details.add(opId + ": error " + ex.getMessage());
                markOpLog(opId, "failed", ex.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("scanned", ops.size());
        result.put("recovered", recovered);
        result.put("skipped", skipped);
        result.put("failed", failed);
        result.put("details", details);
        result.put("transactionNote",
                "standalone MongoDB 无多文档事务；恢复为应用层按 rotationId 回滚，非事务原子性");
        return result;
    }

    public Map<String, Object> previewRotation(Map<String, Object> body) {
        return previewFromBody(body);
    }

    /**
     * P1-1：完整 before/after 人员分布（生效时间点），
     * 并校验重复医生、未知医生、无效组、区间冲突、原组不一致。
     */
    private Map<String, Object> previewFromBody(Map<String, Object> body) {
        String deptCode = str(body, "deptCode");
        Date effectiveFrom = parseShanghai(str(body, "effectiveFrom"));
        Date ref = effectiveFrom != null ? effectiveFrom : new Date();
        Object raw = body.get("rotations");
        List<Map<String, Object>> rotations = new ArrayList<>();
        Set<String> batchDoctors = new HashSet<>();
        if (raw instanceof List<?>) {
            for (Object o : (List<?>) raw) {
                if (o instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> r = (Map<String, Object>) o;
                    rotations.add(r);
                }
            }
        }

        Map<String, List<String>> before = new TreeMap<>();
        Map<String, List<String>> after = new TreeMap<>();
        List<String> conflicts = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Map<String, Object>> assignmentSnapshots = new ArrayList<>();

        // 生效点完整人员分布（来自归属库）
        Map<String, String> doctorCurrentGroup = new HashMap<>(); // doctorId -> groupCode
        Map<String, String> doctorCurrentName = new HashMap<>();
        if (deptCode != null && !deptCode.isBlank()) {
            try {
                List<Document> all = mongo.find(
                        Query.query(Criteria.where("deptCode").is(deptCode.trim())),
                        Document.class, COLL_ASSIGN);
                Map<String, Document> groupDocs = new HashMap<>();
                for (Document g : mongo.find(Query.query(Criteria.where("deptCode").is(deptCode.trim())),
                        Document.class, COLL_GROUPS)) {
                    groupDocs.put(g.getString("groupCode"), g);
                }
                for (Document a : all) {
                    Date from = (Date) a.get("effectiveFrom");
                    Date to = (Date) a.get("effectiveTo");
                    if (!inRange(ref, from, to)) continue;
                    String gc = a.getString("groupCode");
                    String did = a.getString("doctorId");
                    String dname = a.getString("doctorName");
                    if (doctorCurrentGroup.containsKey(did)) {
                        conflicts.add("医生 " + did + " 在生效点存在重叠归属记录");
                    }
                    doctorCurrentGroup.put(did, gc);
                    doctorCurrentName.put(did, dname == null ? did : dname);
                    // 乐观锁快照：预览时记录 id+revision
                    Map<String, Object> snap = new LinkedHashMap<>();
                    snap.put("doctorId", did);
                    snap.put("assignmentId", String.valueOf(a.get("_id")));
                    snap.put("revision", a.get("revision"));
                    snap.put("groupCode", gc);
                    assignmentSnapshots.add(snap);
                    String gname = groupDocs.containsKey(gc)
                            ? nameAt(groupDocs.get(gc), ref) : gc;
                    if (gname == null || gname.isBlank()) gname = gc;
                    before.computeIfAbsent(gname, k -> new ArrayList<>())
                            .add(dname == null ? did : dname);
                }
            } catch (Exception ex) {
                errors.add("读取当前归属失败：" + ex.getMessage());
            }
        }

        // after：在完整 before 基础上应用本次轮换
        // 先按 groupCode 建映射，便于移动
        Map<String, List<String>> beforeByCode = new TreeMap<>();
        Map<String, String> codeToName = new HashMap<>();
        for (Map.Entry<String, List<String>> e : before.entrySet()) {
            // reverse name -> code via doctorCurrentGroup is messy; rebuild from code
        }
        // rebuild before by groupCode
        beforeByCode.clear();
        for (Map.Entry<String, String> e : doctorCurrentGroup.entrySet()) {
            String did = e.getKey();
            String gc = e.getValue();
            String dname = doctorCurrentName.getOrDefault(did, did);
            beforeByCode.computeIfAbsent(gc, k -> new ArrayList<>()).add(dname);
        }

        Map<String, List<String>> afterByCode = new TreeMap<>();
        for (Map.Entry<String, List<String>> e : beforeByCode.entrySet()) {
            afterByCode.put(e.getKey(), new ArrayList<>(e.getValue()));
        }

        Set<String> movedDoctors = new HashSet<>();
        for (Map<String, Object> r : rotations) {
            String doctorId = str(r, "doctorId");
            if (doctorId == null || doctorId.isBlank()) {
                errors.add("存在空 doctorId");
                continue;
            }
            doctorId = doctorId.trim();
            if (!batchDoctors.add(doctorId)) {
                errors.add("同一批次重复医生：" + doctorId);
            }
            String toGroup = str(r, "toGroupCode");
            String fromGroup = str(r, "fromGroupCode");
            if (toGroup == null || toGroup.isBlank()) {
                errors.add("医生 " + doctorId + " 未选择目标医疗组");
                continue;
            }
            toGroup = toGroup.trim();
            if (deptCode != null && !deptCode.isBlank()) {
                long gc = mongo.count(Query.query(Criteria.where("deptCode").is(deptCode.trim())
                        .and("groupCode").is(toGroup)), COLL_GROUPS);
                if (gc == 0) errors.add("目标医疗组不存在：" + toGroup);
                if (fromGroup != null && !fromGroup.isBlank()) {
                    long fc = mongo.count(Query.query(Criteria.where("deptCode").is(deptCode.trim())
                            .and("groupCode").is(fromGroup.trim())), COLL_GROUPS);
                    if (fc == 0) errors.add("原医疗组不存在：" + fromGroup);
                }
            }

            String currentGc = doctorCurrentGroup.get(doctorId);
            boolean known = currentGc != null;
            if (!known) {
                warnings.add("医生 " + doctorId + " 在生效点无当前归属记录（将新建）");
            } else {
                if (fromGroup != null && !fromGroup.isBlank() && !fromGroup.trim().equals(currentGc)) {
                    conflicts.add("医生 " + doctorId + " 当前组为 " + currentGc
                            + "，与填写原组 " + fromGroup.trim() + " 不一致");
                }
                try {
                    String excludeId = null;
                    Document cur = findActiveAssignment(deptCode == null ? "" : deptCode.trim(),
                            doctorId, ref);
                    if (cur != null) excludeId = String.valueOf(cur.get("_id"));
                    assertNoOverlap(deptCode == null ? "" : deptCode.trim(),
                            doctorId, ref, null, excludeId);
                } catch (IllegalArgumentException ex) {
                    conflicts.add(ex.getMessage());
                }
            }

            if (movedDoctors.add(doctorId)) {
                final String fid = doctorId;
                String fromGc = known ? currentGc
                        : ((fromGroup != null && !fromGroup.isBlank()) ? fromGroup.trim() : null);
                if (fromGc != null) {
                    List<String> list = afterByCode.get(fromGc);
                    if (list != null) {
                        final String dname = doctorCurrentName.getOrDefault(fid, fid);
                        list.removeIf(x -> x.equals(dname) || x.equals(fid));
                    }
                }
                afterByCode.computeIfAbsent(toGroup, k -> new ArrayList<>())
                        .add(doctorCurrentName.getOrDefault(fid, fid));
            }
        }

        // 转换 code → name 输出
        Map<String, Document> groupDocs = new HashMap<>();
        if (deptCode != null && !deptCode.isBlank()) {
            for (Document g : mongo.find(Query.query(Criteria.where("deptCode").is(deptCode.trim())),
                    Document.class, COLL_GROUPS)) {
                groupDocs.put(g.getString("groupCode"), g);
            }
        }
        for (Map.Entry<String, List<String>> e : beforeByCode.entrySet()) {
            Document g = groupDocs.get(e.getKey());
            String name = g != null ? nameAt(g, ref) : e.getKey();
            if (name == null || name.isBlank()) name = e.getKey();
            before.put(name, e.getValue());
        }
        for (Map.Entry<String, List<String>> e : afterByCode.entrySet()) {
            Document g = groupDocs.get(e.getKey());
            String name = g != null ? nameAt(g, ref) : e.getKey();
            if (name == null || name.isBlank()) name = e.getKey();
            after.put(name, e.getValue());
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("effectiveFrom", fmt(effectiveFrom));
        result.put("before", before);
        result.put("after", after);
        result.put("beforeByGroupCode", beforeByCode);
        result.put("afterByGroupCode", afterByCode);
        result.put("conflicts", conflicts);
        result.put("errors", errors);
        result.put("warnings", warnings);
        result.put("valid", errors.isEmpty() && conflicts.isEmpty());
        result.put("doctorCount", rotations.size());
        result.put("duplicateDoctors", batchDoctors.size() != rotations.size());
        result.put("assignmentSnapshots", assignmentSnapshots);
        result.put("previewGeneratedAt", fmt(new Date()));
        return result;
    }

    private Document findActiveAssignment(String deptCode, String doctorId, Date at) {
        Date ref = at == null ? new Date() : at;
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode)
                        .and("doctorId").is(doctorId)
                        .and("status").in("active", "ended")),
                Document.class, COLL_ASSIGN);
        Document best = null;
        for (Document d : docs) {
            Date from = (Date) d.get("effectiveFrom");
            Date to = (Date) d.get("effectiveTo");
            if (inRange(ref, from, to)) {
                if (best == null || from.after((Date) best.get("effectiveFrom"))) best = d;
            }
        }
        return best;
    }

    private void assertNoOverlap(String deptCode, String doctorId, Date from, Date to, String excludeId) {
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode)
                        .and("doctorId").is(doctorId)),
                Document.class, COLL_ASSIGN);
        for (Document d : docs) {
            if (excludeId != null && excludeId.equals(String.valueOf(d.get("_id")))) continue;
            Date of = (Date) d.get("effectiveFrom");
            Date ot = (Date) d.get("effectiveTo");
            if (overlaps(from, to, of, ot)) {
                throw new IllegalArgumentException("医生 " + doctorId + " 在所选时间区间与现有归属重叠（"
                        + fmt(of) + " ~ " + fmt(ot) + "）");
            }
        }
    }

    private void assertDoctorExists(String deptCode, String doctorId, String doctorName) {
        long c = mongo.count(Query.query(Criteria.where("deptCode").is(deptCode)
                .and("bedDoctorId").is(doctorId)
                .and("status").nin("invalid", "invaild")), patientCollection);
        if (c == 0) {
            long a = mongo.count(Query.query(Criteria.where("deptCode").is(deptCode)
                    .and("doctorId").is(doctorId)), COLL_ASSIGN);
            if (a == 0) {
                throw new IllegalArgumentException("医生 ID " + doctorId + " 在该科室患者数据中不存在");
            }
        }
    }

    private void assertGroupExists(String deptCode, String groupCode) {
        long c = mongo.count(Query.query(Criteria.where("deptCode").is(deptCode)
                .and("groupCode").is(groupCode)), COLL_GROUPS);
        if (c == 0) throw new IllegalArgumentException("医疗组不存在：" + groupCode);
    }

    private String resolveDoctorName(String deptCode, String doctorId) {
        Document p = mongo.findOne(Query.query(Criteria.where("deptCode").is(deptCode)
                .and("bedDoctorId").is(doctorId)), Document.class, patientCollection);
        return p != null && p.getString("bedDoctor") != null ? p.getString("bedDoctor") : doctorId;
    }

    // ================= 锁 / 审计 =================

    /**
     * 原子获取锁：insert 竞争唯一 _id；过期锁条件 update 抢占。
     * operationId 为 UUID；release 仅匹配自己的 operationId。
     */
    private void acquireLock(String deptCode, String operationId, String operator) {
        long now = System.currentTimeMillis();
        Date lockedUntil = new Date(now + lockTtlMs);
        Document lockDoc = new Document("_id", deptCode)
                .append("operationId", operationId)
                .append("lockedBy", operator)
                .append("lockedAt", new Date(now))
                .append("lockedUntil", lockedUntil)
                .append("ttlMs", lockTtlMs);
        try {
            mongo.insert(lockDoc, COLL_LOCK);
            return;
        } catch (Exception insertEx) {
            Date cutoff = new Date(now);
            boolean stolen = mongo.updateFirst(
                    Query.query(Criteria.where("_id").is(deptCode)
                            .orOperator(
                                    Criteria.where("lockedUntil").lt(cutoff),
                                    Criteria.where("lockedUntil").is(null)
                            )),
                    new Update().set("operationId", operationId)
                            .set("lockedBy", operator)
                            .set("lockedAt", new Date(now))
                            .set("lockedUntil", lockedUntil)
                            .set("ttlMs", lockTtlMs),
                    COLL_LOCK
            ).getMatchedCount() > 0;
            if (!stolen) {
                Document existing = mongo.findOne(
                        Query.query(Criteria.where("_id").is(deptCode)), Document.class, COLL_LOCK);
                String holder = existing == null ? null : existing.getString("operationId");
                if (operationId.equals(holder)) {
                    return;
                }
                throw new ConcurrentModificationException(
                        "该科室医疗组操作正在进行中（op=" + holder + "），请稍后重试");
            }
        }
    }

    /**
     * 续期：必须同时匹配 deptCode + operationId。
     * @return false 表示锁已不在自己名下，调用方必须停止后续写入
     */
    private boolean renewLock(String deptCode, String operationId) {
        try {
            Date until = new Date(System.currentTimeMillis() + lockTtlMs);
            var res = mongo.updateFirst(
                    Query.query(Criteria.where("_id").is(deptCode)
                            .and("operationId").is(operationId)),
                    new Update().set("lockedUntil", until)
                            .set("renewedAt", new Date())
                            .set("ttlMs", lockTtlMs),
                    COLL_LOCK);
            return res.getMatchedCount() > 0;
        } catch (Exception ex) {
            log.error("锁续期异常 dept={} op={}", deptCode, operationId, ex);
            return false;
        }
    }

    private void releaseLock(String deptCode, String operationId) {
        try {
            // 只释放自己的锁，禁止删除他人锁
            mongo.remove(Query.query(Criteria.where("_id").is(deptCode)
                    .and("operationId").is(operationId)), COLL_LOCK);
        } catch (Exception ignore) {
            // TTL 过期兜底
        }
    }

    /** 兼容旧调用名（测试/内部） */
    private void lock(String deptCode, String operator) {
        acquireLock(deptCode, UUID.randomUUID().toString(), operator);
    }

    private void unlock(String deptCode) {
        try {
            mongo.remove(Query.query(Criteria.where("_id").is(deptCode)
                    .and("operationId").exists(false)), COLL_LOCK);
        } catch (Exception ignore) {
            // noop
        }
    }

    private void audit(String deptCode, String action, String target, String operator, String detail) {
        try {
            mongo.insert(new Document("deptCode", deptCode)
                    .append("action", action)
                    .append("target", target == null ? "" : target)
                    .append("operator", operator == null ? "system" : operator)
                    .append("detail", detail == null ? "" : detail)
                    .append("at", new Date()), COLL_AUDIT);
        } catch (Exception ex) {
            log.warn("审计写入失败: {}", ex.getMessage());
        }
    }

    public List<Map<String, Object>> listAudit(String dept) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode))
                        .with(org.springframework.data.domain.Sort.by(
                                org.springframework.data.domain.Sort.Direction.DESC, "at"))
                        .limit(100),
                Document.class, COLL_AUDIT);
        return docs.stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", fmt((Date) d.get("at")));
            m.put("action", d.getString("action"));
            m.put("target", d.getString("target"));
            m.put("operator", d.getString("operator"));
            m.put("detail", d.getString("detail"));
            return m;
        }).collect(Collectors.toList());
    }

    // ================= 事件归属（供 WorkloadService） =================

    public static class AssignmentIndex {
        final List<Document> assignments;
        final Map<String, Document> groupsByCode;

        AssignmentIndex(List<Document> assignments, Map<String, Document> groupsByCode) {
            this.assignments = assignments;
            this.groupsByCode = groupsByCode;
        }
    }

    public AssignmentIndex loadIndex(String deptCode) {
        return assignCache.computeIfAbsent(deptCode, d -> {
            List<Document> assigns = mongo.find(Query.query(Criteria.where("deptCode").is(d)),
                    Document.class, COLL_ASSIGN);
            List<Document> groups = mongo.find(Query.query(Criteria.where("deptCode").is(d)),
                    Document.class, COLL_GROUPS);
            Map<String, Document> gmap = new HashMap<>();
            for (Document g : groups) gmap.put(g.getString("groupCode"), g);
            return new AssignmentIndex(assigns, gmap);
        });
    }

    public void invalidate(String deptCode) {
        if (deptCode != null) assignCache.remove(deptCode);
    }

    /**
     * 事件 → 医疗组显示名。
     * @return {groupCode, groupName} 或 UNASSIGNED
     */
    public Map<String, String> resolveGroupAt(String deptCode, String doctorId, Date eventTime) {
        Map<String, String> unassigned = Map.of("groupCode", "", "groupName", UNASSIGNED);
        if (doctorId == null || doctorId.isBlank() || eventTime == null) {
            return unassigned;
        }
        AssignmentIndex idx = loadIndex(deptCode);
        Document hit = null;
        for (Document a : idx.assignments) {
            if (!doctorId.trim().equals(a.getString("doctorId"))) continue;
            Date from = (Date) a.get("effectiveFrom");
            Date to = (Date) a.get("effectiveTo");
            if (inRange(eventTime, from, to)) {
                if (hit == null || (from != null && hit.get("effectiveFrom") != null
                        && from.after((Date) hit.get("effectiveFrom")))) {
                    hit = a;
                }
            }
        }
        if (hit == null) return unassigned;
        String groupCode = hit.getString("groupCode");
        Document groupDoc = idx.groupsByCode.get(groupCode);
        String name;
        if (groupDoc != null) {
            name = nameAt(groupDoc, eventTime);
            if (name == null || name.isBlank()) name = groupCode;
        } else {
            name = groupCode;
        }
        Map<String, String> out = new LinkedHashMap<>();
        out.put("groupCode", groupCode == null ? "" : groupCode);
        out.put("groupName", name);
        return out;
    }

    /** 是否已配置过任何历史归属（用于质量提示） */
    public boolean hasAnyAssignments(String deptCode) {
        return loadIndex(deptCode).assignments != null && !loadIndex(deptCode).assignments.isEmpty();
    }

    // ================= helpers =================

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static String requireCode(String v) {
        if (v == null || v.trim().isEmpty()) throw new IllegalArgumentException("编码不能为空");
        String s = v.trim();
        if (s.length() > 64 || s.indexOf('\0') >= 0) throw new IllegalArgumentException("编码无效");
        return s;
    }

    private static String requireName(String v) {
        if (v == null || v.trim().isEmpty()) throw new IllegalArgumentException("名称不能为空");
        String s = v.trim();
        if (s.length() > 100) throw new IllegalArgumentException("名称过长");
        if (UNGROUPED.equals(s) || UNASSIGNED.equals(s)) throw new IllegalArgumentException("系统保留名称");
        return s;
    }

    private Map<String, Object> assignToMap(Document doc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", String.valueOf(doc.get("_id")));
        m.put("deptCode", doc.getString("deptCode"));
        m.put("doctorId", doc.getString("doctorId"));
        m.put("doctorName", doc.getString("doctorName"));
        m.put("groupCode", doc.getString("groupCode"));
        m.put("effectiveFrom", fmt((Date) doc.get("effectiveFrom")));
        m.put("effectiveTo", fmt((Date) doc.get("effectiveTo")));
        m.put("status", doc.getString("status"));
        m.put("reason", doc.getString("reason"));
        m.put("revision", ((Number) doc.get("revision")).longValue());
        m.put("createdBy", doc.getString("createdBy"));
        m.put("updatedBy", doc.getString("updatedBy"));
        Document g = mongo.findOne(Query.query(Criteria.where("deptCode").is(doc.getString("deptCode"))
                .and("groupCode").is(doc.getString("groupCode"))), Document.class, COLL_GROUPS);
        m.put("groupName", g != null ? nameAt(g, new Date()) : doc.getString("groupCode"));
        return m;
    }

    /** 当前在组人员（active 且 now 在区间内） */
    public Map<String, List<Map<String, Object>>> currentMembers(String dept) {
        String deptCode = DepartmentGroupMappingService.deptCode(dept);
        Date now = new Date();
        Map<String, List<Map<String, Object>>> byGroup = new TreeMap<>();
        List<Document> docs = mongo.find(Query.query(Criteria.where("deptCode").is(deptCode)),
                Document.class, COLL_ASSIGN);
        for (Document d : docs) {
            Date from = (Date) d.get("effectiveFrom");
            Date to = (Date) d.get("effectiveTo");
            if (!inRange(now, from, to)) continue;
            if ("ended".equals(d.getString("status")) && to != null && to.before(now)) continue;
            String gc = d.getString("groupCode");
            byGroup.computeIfAbsent(gc, k -> new ArrayList<>()).add(assignToMap(d));
        }
        return byGroup;
    }
}
