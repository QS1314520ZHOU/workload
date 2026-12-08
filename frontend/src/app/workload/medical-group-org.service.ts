import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable } from 'rxjs';
import { environment } from '../../environments/environment';

export interface GroupNameHistoryItem {
  groupName: string;
  effectiveFrom: string | null;
  effectiveTo: string | null;
}

export interface MedicalGroupItem {
  id: string;
  deptCode: string;
  groupCode: string;
  status: string;
  revision: number;
  nameHistory: GroupNameHistoryItem[];
  currentName?: string;
}

export interface AssignmentItem {
  id: string;
  deptCode: string;
  doctorId: string;
  doctorName: string;
  groupCode: string;
  groupName?: string;
  effectiveFrom: string | null;
  effectiveTo: string | null;
  status: string;
  reason?: string;
  revision: number;
}

export interface RotationRow {
  doctorId: string;
  doctorName?: string;
  fromGroupCode?: string;
  toGroupCode: string;
}

export interface GroupListResponse {
  groups: MedicalGroupItem[];
  currentMembers: Record<string, AssignmentItem[]>;
  editingEnabled: boolean;
}

export interface AssignmentListResponse {
  assignments: AssignmentItem[];
  groups: MedicalGroupItem[];
  currentMembers: Record<string, AssignmentItem[]>;
  editingEnabled: boolean;
}

@Injectable({ providedIn: 'root' })
export class MedicalGroupOrgService {
  private readonly base = environment.apiUrl + '/api';

  constructor(private http: HttpClient) { }

  listGroups(dept: string): Observable<GroupListResponse> {
    return this.http.get<GroupListResponse>(
      `${this.base}/medical-groups/${encodeURIComponent(dept)}`);
  }

  createGroup(body: {
    deptCode: string; groupCode: string; groupName: string; effectiveFrom?: string;
  }, key: string): Observable<MedicalGroupItem> {
    return this.http.post<MedicalGroupItem>(`${this.base}/medical-groups`, body, {
      headers: { 'X-Group-Edit-Key': key }
    });
  }

  updateGroup(id: string, body: {
    revision: number; groupName?: string; effectiveFrom?: string; status?: string;
  }, key: string): Observable<MedicalGroupItem> {
    return this.http.put<MedicalGroupItem>(`${this.base}/medical-groups/${encodeURIComponent(id)}`, body, {
      headers: { 'X-Group-Edit-Key': key }
    });
  }

  listAssignments(dept: string): Observable<AssignmentListResponse> {
    return this.http.get<AssignmentListResponse>(
      `${this.base}/medical-group-assignments/${encodeURIComponent(dept)}`);
  }

  createAssignment(body: {
    deptCode: string; doctorId: string; doctorName?: string; groupCode: string;
    effectiveFrom: string; effectiveTo?: string; reason?: string;
  }, key: string): Observable<AssignmentItem> {
    return this.http.post<AssignmentItem>(`${this.base}/medical-group-assignments`, body, {
      headers: { 'X-Group-Edit-Key': key }
    });
  }

  preview(body: unknown): Observable<Record<string, unknown>> {
    return this.http.post<Record<string, unknown>>(
      `${this.base}/medical-group-assignments/preview`, body);
  }

  batchRotation(body: {
    deptCode: string; effectiveFrom: string; reason?: string; rotations: RotationRow[];
  }, key: string): Observable<Record<string, unknown>> {
    return this.http.post<Record<string, unknown>>(
      `${this.base}/medical-group-assignments/batch-rotation`, body, {
        headers: { 'X-Group-Edit-Key': key }
      });
  }

  history(dept: string, q: { doctorId?: string; groupCode?: string; from?: string; to?: string }): Observable<{ items: AssignmentItem[] }> {
    let params = new HttpParams().set('dept', dept);
    if (q.doctorId) params = params.set('doctorId', q.doctorId);
    if (q.groupCode) params = params.set('groupCode', q.groupCode);
    if (q.from) params = params.set('from', q.from);
    if (q.to) params = params.set('to', q.to);
    return this.http.get<{ items: AssignmentItem[] }>(
      `${this.base}/medical-group-assignments/history`, { params });
  }

  audit(dept: string): Observable<{ items: Array<Record<string, string>> }> {
    return this.http.get<{ items: Array<Record<string, string>> }>(
      `${this.base}/medical-group-assignments/audit/${encodeURIComponent(dept)}`);
  }
}
