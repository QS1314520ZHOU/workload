package com.patientcard.patient_card_backend.controller;

import com.patientcard.patient_card_backend.model.workload.MedicalGroupWorkloadResponse;
import com.patientcard.patient_card_backend.service.WorkloadService;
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
}
