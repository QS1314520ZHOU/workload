import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable } from '@angular/core';
import { Observable } from 'rxjs';
import { environment } from '../../environments/environment';

export interface GroupMappingRow {
  source: string;
  display: string;
}

export interface GroupMappingsResponse {
  revision: number;
  mappings: GroupMappingRow[];
  availableGroups: string[];
  editingEnabled: boolean;
}

@Injectable({ providedIn: 'root' })
export class GroupMappingService {
  private readonly base = environment.apiUrl + '/api/group-mappings';

  constructor(private http: HttpClient) { }

  get(deptCode: string): Observable<GroupMappingsResponse> {
    return this.http.get<GroupMappingsResponse>(
      `${this.base}/${encodeURIComponent(deptCode)}`);
  }

  save(deptCode: string, revision: number, mappings: GroupMappingRow[], editKey: string): Observable<{ saved: boolean }> {
    return this.http.put<{ saved: boolean }>(
      `${this.base}/${encodeURIComponent(deptCode)}`,
      { revision, mappings },
      { headers: { 'X-Group-Edit-Key': editKey } });
  }
}
