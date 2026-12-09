package com.patientcard.patient_card_backend.model.workload;

import lombok.Data;

@Data
public class MedicalGroupWorkloadRow {
    /** 医疗组编码；当前库无独立编码时与 groupName 相同，供前端排序/稳定 key */
    private String groupCode;
    private String groupName;
    private WorkloadCounts counts = new WorkloadCounts();
}
