import { Component, NgZone, OnDestroy, OnInit } from '@angular/core';
import { environment } from '../../environments/environment';
import {
  GroupMappingRow,
  GroupMappingService
} from './group-mapping.service';
import {
  MedicalGroupWorkloadResponse,
  WorkloadCounts,
  WorkloadService
} from './workload.service';

type PeriodKey = 'today' | 'week' | 'month' | 'custom';

interface SortState {
  key: keyof WorkloadCounts | 'groupName';
  dir: 1 | -1;
}

@Component({
  selector: 'app-workload',
  templateUrl: './workload.component.html',
  styleUrls: ['./workload.component.css']
})
export class WorkloadComponent implements OnInit, OnDestroy {
  deptCode = '';
  deptUnavailable = false;
  loading = false;
  errorMessage = '';
  response: MedicalGroupWorkloadResponse | null = null;
  period: PeriodKey = 'month';
  customStart = '';
  customEnd = '';
  sort: SortState = { key: 'groupName', dir: 1 };

  groupDialogOpen = false;
  adminOpen = false;
  groupRows: GroupMappingRow[] = [];
  groupRevision = 0;
  groupEditKey = '';
  groupStatus = '';
  groupStatusError = false;
  groupSaving = false;
  editingEnabled = false;

  private requestSequence = 0;
  private handshakeTimer?: ReturnType<typeof setInterval>;
  private handshakeTried = 0;
  private readonly handshakeIntervalMs = 2000;
  private readonly handshakeMaxRetry = 5;

  private readonly messageHandler = (event: MessageEvent): void => {
    if (!this.isAllowedOrigin(event.origin)) {
      return;
    }
    const data = event.data as { type?: string; patient?: Record<string, unknown> } | null;
    if (!data || data.type !== 'SmartCare') {
      return;
    }
    const patient = data.patient || {};
    const raw = patient['deptCode'] || patient['deptCode2'] || '';
    const deptCode = String(raw).trim();
    if (!deptCode) {
      this.ngZone.run(() => {
        this.deptUnavailable = true;
        this.deptCode = '';
        this.response = null;
        this.errorMessage = '科室信息不可用：宿主未返回 deptCode/deptCode2';
        this.stopHandshake();
      });
      return;
    }
    this.ngZone.run(() => {
      this.deptUnavailable = false;
      this.stopHandshake();
      if (deptCode !== this.deptCode) {
        this.deptCode = deptCode;
        this.load();
      } else if (!this.response && !this.loading) {
        this.load();
      }
    });
  };

  constructor(
    private workloadService: WorkloadService,
    private groupMappingService: GroupMappingService,
    private ngZone: NgZone
  ) { }

  ngOnInit(): void {
    window.addEventListener('message', this.messageHandler);
    this.initCustomRange();
    const queryDept = new URLSearchParams(window.location.search).get('deptCode');
    if (queryDept && queryDept.trim()) {
      this.deptCode = queryDept.trim();
      this.load();
    } else {
      this.startHandshake();
    }
  }

  ngOnDestroy(): void {
    window.removeEventListener('message', this.messageHandler);
    this.stopHandshake();
  }

  setPeriod(period: PeriodKey): void {
    this.period = period;
    if (period !== 'custom') {
      this.load();
    } else if (this.customStart && this.customEnd) {
      this.load();
    }
  }

  onCustomChange(): void {
    if (this.period === 'custom' && this.customStart && this.customEnd) {
      this.load();
    }
  }

  refresh(): void {
    this.load();
  }

  openGroupSettings(): void {
    if (!this.deptCode) {
      return;
    }
    this.groupDialogOpen = true;
    this.groupRows = [];
    this.groupRevision = 0;
    this.groupEditKey = '';
    this.groupStatus = '正在读取配置…';
    this.groupStatusError = false;
    this.groupSaving = false;
    this.editingEnabled = false;
    this.groupMappingService.get(this.deptCode).subscribe({
      next: data => {
        if (!this.groupDialogOpen) {
          return;
        }
        this.groupRevision = data.revision;
        this.editingEnabled = !!data.editingEnabled;
        const mapped = new Map((data.mappings || []).map(x => [x.source, x.display]));
        const names = new Set([...(data.availableGroups || []), ...mapped.keys()]);
        this.groupRows = [...names]
          .sort((a, b) => a.localeCompare(b, 'zh'))
          .map(name => ({ source: name, display: mapped.get(name) || '' }));
        if (!this.groupRows.length) {
          this.groupRows = [{ source: '', display: '' }];
        }
        this.groupStatus = this.editingEnabled
          ? '修改后点击保存，工作量刷新后按显示名合并。'
          : '尚未设置组别管理口令，请联系管理员配置后重启服务。';
        this.groupStatusError = !this.editingEnabled;
      },
      error: () => {
        this.groupStatus = '读取失败，请稍后重试';
        this.groupStatusError = true;
      }
    });
  }

  closeGroupSettings(): void {
    this.groupDialogOpen = false;
    this.groupEditKey = '';
  }

  addGroupRow(): void {
    this.groupRows.push({ source: '', display: '' });
  }

  removeGroupRow(index: number): void {
    this.groupRows.splice(index, 1);
  }

  saveGroupSettings(): void {
    if (!this.deptCode || !this.editingEnabled || this.groupSaving) {
      return;
    }
    const mapping: GroupMappingRow[] = [];
    const seen = new Set<string>();
    for (const row of this.groupRows) {
      const source = (row.source || '').trim();
      const display = (row.display || '').trim();
      if (!source && !display) {
        continue;
      }
      if (!source) {
        this.groupStatus = '请填写原组别名称。';
        this.groupStatusError = true;
        return;
      }
      if (!display) {
        continue;
      }
      if (source === '未分组' || display === '未分组'
        || source === '未归属医疗组' || display === '未归属医疗组') {
        this.groupStatus = '“未分组 / 未归属医疗组”为系统保留名称。';
        this.groupStatusError = true;
        return;
      }
      if (seen.has(source)) {
        this.groupStatus = `原组别重复：${source}`;
        this.groupStatusError = true;
        return;
      }
      seen.add(source);
      mapping.push({ source, display });
    }
    const key = (this.groupEditKey || '').trim();
    if (!key) {
      this.groupStatus = '请输入组别管理口令。';
      this.groupStatusError = true;
      return;
    }
    this.groupSaving = true;
    this.groupStatus = '正在保存…';
    this.groupStatusError = false;
    this.groupMappingService.save(this.deptCode, this.groupRevision, mapping, key).subscribe({
      next: () => {
        this.groupSaving = false;
        this.closeGroupSettings();
        this.load();
      },
      error: err => {
        this.groupSaving = false;
        this.groupStatus = (err?.error && err.error.error) || '保存失败，请重试';
        this.groupStatusError = true;
      }
    });
  }

  toggleSort(key: keyof WorkloadCounts | 'groupName'): void {
    if (this.sort.key === key) {
      this.sort = { key, dir: this.sort.dir === 1 ? -1 : 1 };
    } else {
      this.sort = { key, dir: key === 'groupName' ? 1 : -1 };
    }
  }

  sortedGroups(): MedicalGroupWorkloadResponse['groups'] {
    const groups = (this.response?.groups || []).slice();
    const { key, dir } = this.sort;
    groups.sort((a, b) => {
      if (key === 'groupName') {
        return a.groupName.localeCompare(b.groupName, 'zh-Hans-CN') * dir;
      }
      const av = a.counts[key] ?? 0;
      const bv = b.counts[key] ?? 0;
      return (av - bv) * dir;
    });
    return groups;
  }

  periodLabel(): string {
    switch (this.period) {
      case 'today': return '今日';
      case 'week': return '本周';
      case 'month': return '本月';
      default: return '自定义';
    }
  }

  private load(): void {
    if (!this.deptCode) {
      return;
    }
    const range = this.resolveRange();
    if (!range) {
      this.errorMessage = '请选择完整的自定义时间范围';
      return;
    }
    const sequence = ++this.requestSequence;
    this.loading = true;
    this.errorMessage = '';
    this.workloadService.getMedicalGroups(this.deptCode, range[0], range[1]).subscribe({
      next: body => {
        if (sequence !== this.requestSequence) {
          return;
        }
        this.loading = false;
        if (body && body.success) {
          this.response = body;
          this.errorMessage = '';
        } else {
          this.response = null;
          this.errorMessage = (body && body.error) || '工作量数据加载失败';
        }
      },
      error: () => {
        if (sequence !== this.requestSequence) {
          return;
        }
        this.loading = false;
        this.response = null;
        this.errorMessage = '工作量数据加载失败，请刷新重试';
      }
    });
  }

  private resolveRange(): [string, string] | null {
    const now = new Date();
    const pad = (n: number) => String(n).padStart(2, '0');
    const fmtLocal = (d: Date) =>
      `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
    const startOfDay = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate());
    if (this.period === 'today') {
      const s = startOfDay(now);
      const e = new Date(s.getTime() + 24 * 3600 * 1000);
      return [fmtLocal(s), fmtLocal(e)];
    }
    if (this.period === 'week') {
      const day = now.getDay() === 0 ? 7 : now.getDay();
      const s = new Date(startOfDay(now).getTime() - (day - 1) * 24 * 3600 * 1000);
      const e = new Date(s.getTime() + 7 * 24 * 3600 * 1000);
      return [fmtLocal(s), fmtLocal(e)];
    }
    if (this.period === 'month') {
      const s = new Date(now.getFullYear(), now.getMonth(), 1);
      const e = new Date(now.getFullYear(), now.getMonth() + 1, 1);
      return [fmtLocal(s), fmtLocal(e)];
    }
    if (this.customStart && this.customEnd) {
      const s = new Date(this.customStart + 'T00:00:00');
      const e = new Date(this.customEnd + 'T00:00:00');
      if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime()) || e <= s) {
        return null;
      }
      // 自定义按左闭右开：结束日 +1 天
      const e2 = new Date(e.getTime() + 24 * 3600 * 1000);
      return [fmtLocal(s), fmtLocal(e2)];
    }
    return null;
  }

  private initCustomRange(): void {
    const now = new Date();
    const pad = (n: number) => String(n).padStart(2, '0');
    const fmt = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
    this.customStart = fmt(new Date(now.getFullYear(), now.getMonth(), 1));
    this.customEnd = fmt(now);
  }

  private startHandshake(): void {
    if (this.deptCode || this.handshakeTimer || window.parent === window) {
      return;
    }
    this.handshakeTried = 0;
    const tryOnce = (): void => {
      if (this.deptCode) {
        this.stopHandshake();
        return;
      }
      this.handshakeTried += 1;
      window.parent.postMessage({ type: 'SmartCareReady' }, '*');
      if (this.handshakeTried >= this.handshakeMaxRetry) {
        this.stopHandshake();
      }
    };
    tryOnce();
    this.handshakeTimer = setInterval(tryOnce, this.handshakeIntervalMs);
  }

  private stopHandshake(): void {
    if (this.handshakeTimer) {
      clearInterval(this.handshakeTimer);
      this.handshakeTimer = undefined;
    }
  }

  private isAllowedOrigin(origin: string): boolean {
    const allowed: string[] = environment.allowedMessageOrigins || [];
    return allowed.length === 0 || allowed.includes(origin);
  }

  trackByGroup(_index: number, row: MedicalGroupWorkloadResponse['groups'][0]): string {
    return row.groupCode || row.groupName;
  }
}
