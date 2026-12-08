package com.patientcard.patient_card_backend.service;

import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 医疗组组织档案 + 医生历史归属（V2）。
 * 集合：medicalGroups / medicalGroupAssignments / medicalGroupAuditLogs / medicalGroupOpsLocks
 */
@Slf4j
@Service
public class MedicalGroupOrgService {

    public static final String COLL_GROUPS = "medicalGroups";
    public static final String COLL_ASSIGN = "medicalGroupAssignments";
    public static final String COLL_AUDIT = "medicalGroupAuditLogs";
    public static final String COLL_LOCK = "medicalGroupOpsLocks";

    public static final String UNGROUPED = "未分组";
    public static final String UNASSIGNED = "未归属医疗组";

    private static final ZoneId TZ = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private static final long LOCK_TTL_MS = 60_000L;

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
     * 批量整组轮换：全部成功或全部失败。
     * body: { deptCode, effectiveFrom, reason, rotations: [{doctorId, doctorName, fromGroupCode, toGroupCode}] }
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
        for (Object o : (List<?>) raw) {
            if (!(o instanceof Map)) throw new IllegalArgumentException("rotations 格式错误");
            rotations.add((Map<String, Object>) o);
        }
        if (rotations.size() > 200) throw new IllegalArgumentException("单次轮换最多 200 人");

        lock(deptCode, operator);
        List<Document> closed = new ArrayList<>();
        List<Document> created = new ArrayList<>();
        try {
            // 1) 预校验
            for (Map<String, Object> r : rotations) {
                String doctorId = requireCode(str(r, "doctorId"));
                String toGroup = requireCode(str(r, "toGroupCode"));
                String fromGroup = str(r, "fromGroupCode");
                assertDoctorExists(deptCode, doctorId, str(r, "doctorName"));
                assertGroupExists(deptCode, toGroup);
                if (fromGroup != null && !fromGroup.isBlank()) assertGroupExists(deptCode, fromGroup.trim());

                Document current = findActiveAssignment(deptCode, doctorId, effectiveFrom);
                if (current != null) {
                    String curGroup = current.getString("groupCode");
                    if (fromGroup != null && !fromGroup.isBlank() && !fromGroup.trim().equals(curGroup)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 当前组为 " + curGroup
                                + "，与预期原组 " + fromGroup + " 不符");
                    }
                    // 检查 effectiveFrom 是否落在当前区间内（未来计划可提前结束）
                    Date curFrom = (Date) current.get("effectiveFrom");
                    Date curTo = (Date) current.get("effectiveTo");
                    if (curFrom != null && effectiveFrom.before(curFrom)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 新归属生效时间早于当前归属开始时间");
                    }
                    if (curTo != null && !effectiveFrom.before(curTo)) {
                        throw new IllegalArgumentException("医生 " + doctorId + " 当前归属已结束，无法在该时间轮换");
                    }
                }
                // 新区间预检重叠（不含将被结束的当前记录）
                assertNoOverlap(deptCode, doctorId, effectiveFrom, null, null);
            }

            // 2) 结束旧归属 + 创建新归属
            long now = System.currentTimeMillis();
            String auditId = "ROT-" + now;
            for (Map<String, Object> r : rotations) {
                String doctorId = requireCode(str(r, "doctorId"));
                String toGroup = requireCode(str(r, "toGroupCode"));
                String doctorName = str(r, "doctorName");
                Document current = findActiveAssignment(deptCode, doctorId, effectiveFrom);
                if (current != null) {
                    Query q = Query.query(Criteria.where("_id").is(current.get("_id"))
                            .and("revision").is(((Number) current.get("revision")).longValue()));
                    Update u = new Update().set("effectiveTo", effectiveFrom)
                            .set("status", "ended")
                            .set("updatedAt", new Date(now))
                            .set("updatedBy", operator)
                            .inc("revision", 1);
                    if (mongo.updateFirst(q, u, COLL_ASSIGN).getMatchedCount() == 0) {
                        throw new ConcurrentModificationException("并发修改冲突，轮换已中止");
                    }
                    closed.add(current);
                }
                Document createdDoc = new Document("deptCode", deptCode)
                        .append("doctorId", doctorId)
                        .append("doctorName", doctorName == null || doctorName.isBlank()
                                ? resolveDoctorName(deptCode, doctorId) : doctorName.trim())
                        .append("groupCode", toGroup)
                        .append("effectiveFrom", effectiveFrom)
                        .append("effectiveTo", null)
                        .append("status", "active")
                        .append("reason", reason)
                        .append("rotationId", auditId)
                        .append("createdAt", new Date(now))
                        .append("updatedAt", new Date(now))
                        .append("createdBy", operator)
                        .append("updatedBy", operator)
                        .append("revision", 1L);
                try {
                    mongo.insert(createdDoc, COLL_ASSIGN);
                    created.add(createdDoc);
                } catch (Exception ex) {
                    throw new IllegalStateException("写入新归属失败：" + ex.getMessage(), ex);
                }
            }
            assignCache.remove(deptCode);
            audit(deptCode, "BATCH_ROTATION", auditId, operator,
                    reason + " | " + rotations.size() + " doctors @ " + fmt(effectiveFrom));
            return Map.of(
                    "success", true,
                    "rotationId", auditId,
                    "closedCount", closed.size(),
                    "createdCount", created.size(),
                    "preview", previewFromBody(body)
            );
        } catch (RuntimeException ex) {
            // 回滚
            for (Document c : closed) {
                try {
                    mongo.updateFirst(
                            Query.query(Criteria.where("_id").is(c.get("_id")).and("revision")
                                    .is(((Number) c.get("revision")).longValue() + 1)),
                            new Update().unset("effectiveTo").set("status", "active")
                                    .set("effectiveTo", c.get("effectiveTo"))
                                    .inc("revision", -1),
                            COLL_ASSIGN);
                    // 更稳妥：恢复原值
                    mongo.updateFirst(
                            Query.query(Criteria.where("_id").is(c.get("_id"))),
                            new Update().set("effectiveTo", c.get("effectiveTo"))
                                    .set("status", c.getString("status"))
                                    .set("revision", ((Number) c.get("revision")).longValue() + 1),
                            COLL_ASSIGN);
                } catch (Exception ignore) {
                    log.error("轮换回滚关闭区间失败 id={}", c.get("_id"), ignore);
                }
            }
            for (Document c : created) {
                try {
                    mongo.remove(Query.query(Criteria.where("_id").is(c.get("_id"))), COLL_ASSIGN);
                } catch (Exception ignore) {
                    log.error("轮换回滚删除新纪录失败 id={}", c.get("_id"), ignore);
                }
            }
            assignCache.remove(deptCode);
            audit(deptCode, "BATCH_ROTATION_FAIL", "", operator, ex.getMessage());
            if (ex instanceof ConcurrentModificationException || ex instanceof IllegalArgumentException) {
                throw ex;
            }
            throw new IllegalStateException("批量轮换失败并已尝试回滚：" + ex.getMessage(), ex);
        } finally {
            unlock(deptCode);
        }
    }

    public Map<String, Object> previewRotation(Map<String, Object> body) {
        return previewFromBody(body);
    }

    private Map<String, Object> previewFromBody(Map<String, Object> body) {
        String deptCode = str(body, "deptCode");
        Date effectiveFrom = parseShanghai(str(body, "effectiveFrom"));
        Object raw = body.get("rotations");
        List<Map<String, Object>> rotations = new ArrayList<>();
        if (raw instanceof List<?>) {
            for (Object o : (List<?>) raw) if (o instanceof Map) rotations.add((Map<String, Object>) o);
        }
        Map<String, List<String>> before = new TreeMap<>();
        Map<String, List<String>> after = new TreeMap<>();
        List<String> conflicts = new ArrayList<>();
        if (deptCode != null) {
            try {
                Map<String, Object> list = listAssignments(deptCode);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> all = (List<Map<String, Object>>) list.get("assignments");
                for (Map<String, Object> a : all) {
                    Date from = parseShanghai((String) a.get("effectiveFrom"));
                    Date to = parseShanghai((String) a.get("effectiveTo"));
                    boolean active = from != null && inRange(effectiveFrom == null ? new Date() : effectiveFrom, from, to)
                            && !"ended".equals(a.get("status"));
                    // 当前有效（以 now 或计划日）
                    Date ref = effectiveFrom != null ? effectiveFrom : new Date();
                    if (from != null && inRange(ref, from, to)) {
                        before.computeIfAbsent(String.valueOf(a.get("groupCode")), k -> new ArrayList<>())
                                .add(String.valueOf(a.get("doctorName")));
                    }
                }
            } catch (Exception ignore) {
                // preview best-effort
            }
        }
        for (Map<String, Object> r : rotations) {
            String doctor = str(r, "doctorName");
            if (doctor == null || doctor.isBlank()) doctor = str(r, "doctorId");
            String fromG = str(r, "fromGroupCode");
            String toG = str(r, "toGroupCode");
            if (fromG != null && !fromG.isBlank()) {
                before.computeIfAbsent(fromG.trim(), k -> new ArrayList<>()).add(doctor);
            }
            if (toG != null && !toG.isBlank()) {
                after.computeIfAbsent(toG.trim(), k -> new ArrayList<>()).add(doctor);
            }
        }
        // after 仅展示轮换涉及；完整 after 可再算
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("effectiveFrom", fmt(effectiveFrom));
        result.put("before", before);
        result.put("after", after);
        result.put("conflicts", conflicts);
        result.put("doctorCount", rotations.size());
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

    private void lock(String deptCode, String operator) {
        long now = System.currentTimeMillis();
        Document existing = mongo.findOne(Query.query(Criteria.where("_id").is(deptCode)),
                Document.class, COLL_LOCK);
        if (existing != null) {
            Date lockedAt = (Date) existing.get("lockedAt");
            if (lockedAt != null && now - lockedAt.getTime() < LOCK_TTL_MS) {
                throw new ConcurrentModificationException("该科室医疗组操作正在进行中，请稍后重试");
            }
        }
        mongo.upsert(Query.query(Criteria.where("_id").is(deptCode)),
                new Update().set("lockedAt", new Date(now)).set("lockedBy", operator)
                        .set("ttlMs", LOCK_TTL_MS),
                COLL_LOCK);
        // 二次确认
        Document confirm = mongo.findOne(Query.query(Criteria.where("_id").is(deptCode)
                .and("lockedBy").is(operator)), Document.class, COLL_LOCK);
        if (confirm == null) throw new ConcurrentModificationException("获取操作锁失败");
    }

    private void unlock(String deptCode) {
        try {
            mongo.remove(Query.query(Criteria.where("_id").is(deptCode)), COLL_LOCK);
        } catch (Exception ignore) {
            // lock TTL 会过期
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
