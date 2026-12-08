import { Injectable } from '@angular/core';
import { HttpClient, HttpParams } from '@angular/common/http';
import { Observable } from 'rxjs';
import { environment } from '../../environments/environment';

export interface WorkloadCounts {
  admissionCount: number;
  transferCount: number;
  dischargeCount: number;
  deepVenousPunctureCount: number;
  intubationCount: number;
  bronchoscopyCount: number;
  tracheotomyCount: number;
  /** CRRT 患者人数（非医嘱条数） */
  crrtPatientCount: number;
}

export interface MedicalGroupWorkloadRow {
  groupCode: string;
  groupName: string;
  counts: WorkloadCounts;
}

export interface MedicalGroupWorkloadResponse {
  success: boolean;
  deptCode: string;
  startTime: string;
  endTime: string;
  timezone?: string;
  operationMetric?: string;
  summary: WorkloadCounts;
  groups: MedicalGroupWorkloadRow[];
  qualityNotes?: string[];
  pendingNotes?: string[];
  error?: string;
}

@Injectable({ providedIn: 'root' })
export class WorkloadService {
  private readonly apiUrl = environment.apiUrl + '/api/workload/medical-groups';

  constructor(private http: HttpClient) { }

  getMedicalGroups(deptCode: string, startTime: string, endTime: string): Observable<MedicalGroupWorkloadResponse> {
    const params = new HttpParams()
      .set('deptCode', deptCode)
      .set('startTime', startTime)
      .set('endTime', endTime);
    return this.http.get<MedicalGroupWorkloadResponse>(this.apiUrl, { params });
  }
}
