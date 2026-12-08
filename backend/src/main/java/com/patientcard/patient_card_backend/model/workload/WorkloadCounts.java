package com.patientcard.patient_card_backend.model.workload;

import lombok.Data;

@Data
public class WorkloadCounts {
    private int admissionCount;
    private int transferCount;
    private int dischargeCount;
    /** 深静脉穿刺：操作次数 */
    private int deepVenousPunctureCount;
    /** 气管插管：操作次数 */
    private int intubationCount;
    /** 纤支镜：操作次数（治疗费/灌洗费等同次合并） */
    private int bronchoscopyCount;
    /** 气管切开：操作次数 */
    private int tracheotomyCount;
    /** CRRT：患者人数（周期内去重，非医嘱条数） */
    private int crrtPatientCount;

    public void add(WorkloadCounts other) {
        if (other == null) {
            return;
        }
        this.admissionCount += other.admissionCount;
        this.transferCount += other.transferCount;
        this.dischargeCount += other.dischargeCount;
        this.deepVenousPunctureCount += other.deepVenousPunctureCount;
        this.intubationCount += other.intubationCount;
        this.bronchoscopyCount += other.bronchoscopyCount;
        this.tracheotomyCount += other.tracheotomyCount;
        this.crrtPatientCount += other.crrtPatientCount;
    }
}
