import { Component, Input, OnChanges, SimpleChanges } from '@angular/core';
import {
  AssignmentItem,
  MedicalGroupItem,
  MedicalGroupOrgService,
  RotationRow
} from './medical-group-org.service';

type Tab = 'groups' | 'members' | 'rotation' | 'history';

@Component({
  selector: 'app-medical-group-admin',
  templateUrl: './medical-group-admin.component.html',
  styleUrls: ['./medical-group-admin.component.css']
})
export class MedicalGroupAdminComponent implements OnChanges {
  @Input() deptCode = '';
  @Input() editKey = '';

  tab: Tab = 'groups';
  loading = false;
  message = '';
  messageError = false;

  groups: MedicalGroupItem[] = [];
  assignments: AssignmentItem[] = [];
  currentMembers: Record<string, AssignmentItem[]> = {};
  editingEnabled = true;

  // new group
  newCode = '';
  newName = '';
  newFrom = '';

  // new assignment
  aDoctorId = '';
  aDoctorName = '';
  aGroupCode = '';
  aFrom = '';

  // rotation
  rotFrom = '';
  rotReason = '';
  rotRows: RotationRow[] = [];
  previewData: Record<string, unknown> | null = null;
  previewOpen = false;

  // history
  hDoctorId = '';
  hGroupCode = '';
  hFrom = '';
  hTo = '';
  historyItems: AssignmentItem[] = [];

  auditItems: Array<Record<string, string>> = [];

  constructor(private api: MedicalGroupOrgService) { }

  ngOnChanges(changes: SimpleChanges): void {
    if (changes['deptCode'] && this.deptCode) {
      this.reload();
    }
  }

  setTab(tab: Tab): void {
    this.tab = tab;
    if (tab === 'history') this.loadHistory();
    if (tab === 'groups' || tab === 'members') this.reload();
  }

  reload(): void {
    if (!this.deptCode) return;
    this.loading = true;
    this.message = '';
    this.api.listGroups(this.deptCode).subscribe({
      next: g => {
        this.groups = g.groups || [];
        this.currentMembers = g.currentMembers || {};
        this.editingEnabled = g.editingEnabled !== false;
        this.api.listAssignments(this.deptCode).subscribe({
          next: a => {
            this.assignments = a.assignments || [];
            if (a.currentMembers) this.currentMembers = a.currentMembers;
            if (a.editingEnabled === false) this.editingEnabled = false;
            this.loading = false;
          },
          error: err => { this.loading = false; this.err(err); }
        });
      },
      error: err => { this.loading = false; this.err(err); }
    });
    this.api.audit(this.deptCode).subscribe({
      next: r => this.auditItems = r.items || [],
      error: () => { /* optional */ }
    });
  }

  createGroup(): void {
    if (!this.deptCode || !this.newCode || !this.newName) return;
    this.api.createGroup({
      deptCode: this.deptCode,
      groupCode: this.newCode.trim(),
      groupName: this.newName.trim(),
      effectiveFrom: this.newFrom || undefined
    }, this.editKey).subscribe({
      next: () => { this.ok('医疗组已创建'); this.newCode = ''; this.newName = ''; this.reload(); },
      error: err => this.err(err)
    });
  }

  renameGroup(g: MedicalGroupItem, newName: string): void {
    if (!newName || newName === g.currentName) return;
    this.api.updateGroup(g.id, { revision: g.revision, groupName: newName.trim() }, this.editKey).subscribe({
      next: () => { this.ok('名称已更新，历史名称已保留'); this.reload(); },
      error: err => this.err(err)
    });
  }

  setGroupStatus(g: MedicalGroupItem, status: 'active' | 'disabled'): void {
    this.api.updateGroup(g.id, { revision: g.revision, status }, this.editKey).subscribe({
      next: () => { this.ok(status === 'disabled' ? '医疗组已停用（历史可查）' : '医疗组已启用'); this.reload(); },
      error: err => this.err(err)
    });
  }

  createAssignment(): void {
    if (!this.deptCode || !this.aDoctorId || !this.aGroupCode || !this.aFrom) return;
    this.api.createAssignment({
      deptCode: this.deptCode,
      doctorId: this.aDoctorId.trim(),
      doctorName: this.aDoctorName.trim() || undefined,
      groupCode: this.aGroupCode.trim(),
      effectiveFrom: this.aFrom
    }, this.editKey).subscribe({
      next: () => { this.ok('人员归属已创建'); this.aDoctorId = ''; this.aDoctorName = ''; this.reload(); },
      error: err => this.err(err)
    });
  }

  addRotRow(): void {
    this.rotRows.push({ doctorId: '', doctorName: '', fromGroupCode: '', toGroupCode: '' });
  }

  removeRotRow(i: number): void {
    this.rotRows.splice(i, 1);
    this.previewData = null;
  }

  openPreview(): void {
    if (!this.deptCode || !this.rotFrom || !this.rotRows.length) return;
    const rotations = this.rotRows
      .filter(r => r.doctorId && r.toGroupCode)
      .map(r => ({
        doctorId: r.doctorId.trim(),
        doctorName: r.doctorName || '',
        fromGroupCode: (r.fromGroupCode || '').trim(),
        toGroupCode: r.toGroupCode.trim()
      }));
    if (!rotations.length) { this.show('请填写至少一行医生与目标组', true); return; }
    this.api.preview({ deptCode: this.deptCode, effectiveFrom: this.rotFrom, rotations }).subscribe({
      next: p => { this.previewData = p; this.previewOpen = true; },
      error: err => this.err(err)
    });
  }

  confirmRotation(): void {
    if (!this.deptCode || !this.rotFrom || !this.previewOpen) return;
    const rotations = this.rotRows
      .filter(r => r.doctorId && r.toGroupCode)
      .map(r => ({
        doctorId: r.doctorId.trim(),
        doctorName: r.doctorName || '',
        fromGroupCode: (r.fromGroupCode || '').trim(),
        toGroupCode: r.toGroupCode.trim()
      }));
    this.api.batchRotation({
      deptCode: this.deptCode,
      effectiveFrom: this.rotFrom,
      reason: this.rotReason || '整组轮换',
      rotations
    }, this.editKey).subscribe({
      next: () => {
        this.ok('批量轮换已保存');
        this.previewOpen = false;
        this.previewData = null;
        this.rotRows = [];
        this.rotReason = '';
        this.reload();
      },
      error: err => this.err(err)
    });
  }

  loadHistory(): void {
    if (!this.deptCode) return;
    this.api.history(this.deptCode, {
      doctorId: this.hDoctorId || undefined,
      groupCode: this.hGroupCode || undefined,
      from: this.hFrom || undefined,
      to: this.hTo || undefined
    }).subscribe({
      next: r => this.historyItems = r.items || [],
      error: err => this.err(err)
    });
  }

  groupName(code: string): string {
    const g = this.groups.find(x => x.groupCode === code);
    return g?.currentName || code;
  }

  private ok(msg: string): void { this.show(msg, false); }
  private err(e: any): void {
    this.show(e?.error?.error || e?.error?.message || e?.message || '操作失败', true);
  }
  private show(msg: string, isErr: boolean): void {
    this.message = msg;
    this.messageError = isErr;
  }
}
