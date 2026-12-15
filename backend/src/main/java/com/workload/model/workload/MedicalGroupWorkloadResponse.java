package com.workload.model.workload;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class MedicalGroupWorkloadResponse {
    private boolean success;
    private String deptCode;
    /** 科室名称（department.name），查询失败时回退为编码 */
    private String deptName;
    private String startTime;
    private String endTime;
    private String timezone = "Asia/Shanghai";
    /**
     * 四类操作=已执行有效操作医嘱次数；CRRT=患者人数（周期内按 hisPid 去重）。
     */
    private String operationMetric = "ops_order_count_and_crrt_patient_count";
    private WorkloadCounts summary = new WorkloadCounts();
    private List<MedicalGroupWorkloadRow> groups = new ArrayList<>();
    private List<String> qualityNotes = new ArrayList<>();
    private List<String> pendingNotes = new ArrayList<>();
    private String error;
}
