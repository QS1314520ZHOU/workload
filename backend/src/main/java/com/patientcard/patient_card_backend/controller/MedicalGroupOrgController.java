package com.patientcard.patient_card_backend.controller;

import com.patientcard.patient_card_backend.service.DepartmentGroupMappingService;
import com.patientcard.patient_card_backend.service.MedicalGroupOrgService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.ConcurrentModificationException;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 医疗组档案与人员归属管理。
 * 写操作复用 overview.group-mapping.edit-key（X-Group-Edit-Key）。
 * P1-3：操作人优先取 X-Operator-Id（当前项目无 SSO，标记为待接入，前端传入仅作审计备注，非可信身份）。
 */
@Slf4j
@RestController
@RequestMapping("/api")
@CrossOrigin
public class MedicalGroupOrgController {

    private final MedicalGroupOrgService service;
    private final DepartmentGroupMappingService display;

    public MedicalGroupOrgController(MedicalGroupOrgService service,
                                     DepartmentGroupMappingService display) {
        this.service = service;
        this.display = display;
    }

    private void requireWrite(String key) {
        if (!display.editingEnabled()) {
            throw new IllegalStateException("尚未配置组别管理口令，请联系管理员设置 overview.group-mapping.edit-key");
        }
        if (!display.checkKey(key)) {
            throw new SecurityException("组别管理口令不正确");
        }
    }

    /**
     * P1-3：无 SSO 时操作人 = header 或占位。
     * 待接入正式登录后改为服务端会话用户，不得仅信任前端姓名。
     */
    private String resolveOperator(String operatorHeader) {
        if (operatorHeader != null && !operatorHeader.isBlank()
                && operatorHeader.trim().length() <= 100) {
            return operatorHeader.trim() + "(untrusted-header)";
        }
        return "edit-key-operator(sso-pending)";
    }

    // ---------- 医疗组档案 ----------

    @GetMapping("/medical-groups/{dept}")
    public ResponseEntity<?> listGroups(@PathVariable String dept) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("groups", service.listGroups(dept));
            body.put("currentMembers", service.currentMembers(dept));
            body.put("editingEnabled", display.editingEnabled());
            return ResponseEntity.ok(body);
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PostMapping("/medical-groups")
    public ResponseEntity<?> createGroup(@RequestBody Map<String, Object> body,
                                         @RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                         @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            return ResponseEntity.ok(service.createGroup(
                    str(body, "deptCode"), str(body, "groupCode"), str(body, "groupName"),
                    str(body, "effectiveFrom"), resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PutMapping("/medical-groups/{id}")
    public ResponseEntity<?> updateGroup(@PathVariable String id,
                                         @RequestBody Map<String, Object> body,
                                         @RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                         @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            Long revision = body.get("revision") == null ? null : ((Number) body.get("revision")).longValue();
            return ResponseEntity.ok(service.updateGroup(id, revision,
                    str(body, "groupName"), str(body, "effectiveFrom"),
                    str(body, "status"), resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    // ---------- 人员归属 ----------

    @GetMapping("/medical-group-assignments/{dept}")
    public ResponseEntity<?> listAssignments(@PathVariable String dept) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.putAll(service.listAssignments(dept));
            body.put("currentMembers", service.currentMembers(dept));
            body.put("editingEnabled", display.editingEnabled());
            return ResponseEntity.ok(body);
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @GetMapping("/medical-group-assignments/history")
    public ResponseEntity<?> history(@RequestParam String dept,
                                     @RequestParam(required = false) String doctorId,
                                     @RequestParam(required = false) String groupCode,
                                     @RequestParam(required = false) String from,
                                     @RequestParam(required = false) String to) {
        try {
            Date f = MedicalGroupOrgService.parseShanghai(from);
            Date t = MedicalGroupOrgService.parseShanghai(to);
            return ResponseEntity.ok(service.history(dept, doctorId, groupCode, f, t));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PostMapping("/medical-group-assignments")
    public ResponseEntity<?> create(@RequestBody Map<String, Object> body,
                                    @RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                    @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            return ResponseEntity.ok(service.createAssignment(body, resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PutMapping("/medical-group-assignments/{id}")
    public ResponseEntity<?> update(@PathVariable String id,
                                    @RequestBody Map<String, Object> body,
                                    @RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                    @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            Long revision = body.get("revision") == null ? null : ((Number) body.get("revision")).longValue();
            return ResponseEntity.ok(service.updateAssignment(id, revision, body, resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PostMapping("/medical-group-assignments/batch-rotation")
    public ResponseEntity<?> batchRotation(@RequestBody Map<String, Object> body,
                                           @RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                           @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            return ResponseEntity.ok(service.batchRotation(body, resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @PostMapping("/medical-group-assignments/preview")
    public ResponseEntity<?> preview(@RequestBody Map<String, Object> body) {
        try {
            return ResponseEntity.ok(service.previewRotation(body));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    @GetMapping("/medical-group-assignments/audit/{dept}")
    public ResponseEntity<?> audit(@PathVariable String dept) {
        try {
            return ResponseEntity.ok(Map.of("items", service.listAudit(dept)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    /** 运维：轮换/恢复操作状态查询（不删除历史） */
    @GetMapping("/medical-group-assignments/rotation-ops/{dept}")
    public ResponseEntity<?> rotationOps(@PathVariable String dept) {
        try {
            return ResponseEntity.ok(service.listRotationOps(dept));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    /** 运维：触发一次遗留操作恢复扫描 */
    @PostMapping("/medical-group-assignments/recover")
    public ResponseEntity<?> recover(@RequestHeader(value = "X-Group-Edit-Key", required = false) String key,
                                     @RequestHeader(value = "X-Operator-Id", required = false) String operator) {
        try {
            requireWrite(key);
            return ResponseEntity.ok(service.recoverIncompleteRotations(resolveOperator(operator)));
        } catch (Exception ex) {
            return error(ex);
        }
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    private static ResponseEntity<?> error(Exception ex) {
        log.error("medical-group api error", ex);
        if (ex instanceof IllegalArgumentException) {
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
        if (ex instanceof ConcurrentModificationException) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", ex.getMessage()));
        }
        if (ex instanceof SecurityException || ex instanceof IllegalStateException) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", ex.getMessage()));
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", ex.getMessage() == null ? "操作失败" : ex.getMessage()));
    }
}
