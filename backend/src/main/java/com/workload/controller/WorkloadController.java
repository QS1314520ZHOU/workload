package com.workload.controller;

import com.workload.model.workload.MedicalGroupWorkloadResponse;
import com.workload.service.WorkloadService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 医疗组工作量统计。
 * deptCode 仅作查询范围，不作为鉴权凭证；后续应叠加登录态与科室数据权限。
 */
@Slf4j
@RestController
@RequestMapping("/api/workload")
@CrossOrigin
public class WorkloadController {

    private final WorkloadService workloadService;

    public WorkloadController(WorkloadService workloadService) {
        this.workloadService = workloadService;
    }

    @GetMapping("/medical-groups")
    public ResponseEntity<?> medicalGroups(
            @RequestParam String deptCode,
            @RequestParam String startTime,
            @RequestParam String endTime) {
        try {
            MedicalGroupWorkloadResponse body = workloadService.load(deptCode, startTime, endTime);
            if (!body.isSuccess()) {
                return ResponseEntity.badRequest().body(body);
            }
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest()
                    .body(Map.of("success", false, "error", ex.getMessage()));
        } catch (Exception ex) {
            log.error("工作量统计失败 deptCode={}", deptCode, ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("success", false, "error", "工作量统计失败：" + ex.getMessage()));
        }
    }

    /** 科室下拉：名称 + 编码 */
    @GetMapping("/departments")
    public ResponseEntity<?> departments() {
        try {
            return ResponseEntity.ok(Map.of("items", workloadService.listDepartments()));
        } catch (Exception ex) {
            log.error("list departments failed", ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "获取科室列表失败"));
        }
    }

    /** 医疗组明细：按指标下钻（admission/transfer/discharge/deep/intubation/bronchoscopy/tracheotomy/crrt/all） */
    @GetMapping("/group-detail")
    public ResponseEntity<?> groupDetail(
            @RequestParam String deptCode,
            @RequestParam String startTime,
            @RequestParam String endTime,
            @RequestParam String groupName,
            @RequestParam(required = false, defaultValue = "all") String metric) {
        try {
            Map<String, Object> body = workloadService.loadGroupDetail(
                    deptCode, startTime, endTime, groupName, metric);
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "error", ex.getMessage()));
        } catch (Exception ex) {
            log.error("group detail failed dept={} group={} metric={}", deptCode, groupName, metric, ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("success", false, "error", "明细查询失败：" + ex.getMessage()));
        }
    }
}
