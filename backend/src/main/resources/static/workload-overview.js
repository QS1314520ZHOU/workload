(() => {
  'use strict';

  /* 医疗组工作量面板：复用 overview 的 deptCode 与 postMessage 上下文。
     统计由后端 GET /api/workload/medical-groups 聚合，前端只展示。 */

  const state = {
    deptCode: '',
    period: 'month',
    sequence: 0,
    loading: false,
    data: null,
    sortKey: '',
    sortDir: 1,
  };

  const $ = (id) => document.getElementById(id);

  function esc(value) {
    if (value === null || value === undefined) return '';
    return String(value)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function pad(n) { return String(n).padStart(2, '0'); }

  function fmtLocal(d) {
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  }

  function resolveRange() {
    const now = new Date();
    const startOfDay = (d) => new Date(d.getFullYear(), d.getMonth(), d.getDate());
    if (state.period === 'today') {
      const s = startOfDay(now);
      return [fmtLocal(s), fmtLocal(new Date(s.getTime() + 86400000))];
    }
    if (state.period === 'week') {
      const day = now.getDay() === 0 ? 7 : now.getDay();
      const s = new Date(startOfDay(now).getTime() - (day - 1) * 86400000);
      return [fmtLocal(s), fmtLocal(new Date(s.getTime() + 7 * 86400000))];
    }
    if (state.period === 'month') {
      const s = new Date(now.getFullYear(), now.getMonth(), 1);
      const e = new Date(now.getFullYear(), now.getMonth() + 1, 1);
      return [fmtLocal(s), fmtLocal(e)];
    }
    const startVal = $('workloadStart') && $('workloadStart').value;
    const endVal = $('workloadEnd') && $('workloadEnd').value;
    if (!startVal || !endVal) return null;
    const s = new Date(startVal + 'T00:00:00');
    const e = new Date(endVal + 'T00:00:00');
    if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime()) || e <= s) return null;
    return [fmtLocal(s), fmtLocal(new Date(e.getTime() + 86400000))];
  }

  function periodLabel() {
    return { today: '今日', week: '本周', month: '本月', custom: '自定义' }[state.period] || '';
  }

  function setDeptCode(deptCode) {
    const next = (deptCode || '').trim();
    if (!next) {
      state.deptCode = '';
      return;
    }
    const changed = next !== state.deptCode;
    state.deptCode = next;
    if (changed && !$('workloadModal').hidden) {
      load();
    }
  }

  function openPanel() {
    if (!state.deptCode) {
      showToast('尚未获取科室编码，无法统计工作量');
      return;
    }
    $('workloadModal').hidden = false;
    load();
  }

  function closePanel() {
    $('workloadModal').hidden = true;
  }

  function showToast(text) {
    const el = $('toast');
    if (!el) return;
    el.textContent = text;
    el.hidden = false;
    clearTimeout(showToast._t);
    showToast._t = setTimeout(() => { el.hidden = true; }, 2600);
  }

  function load() {
    if (!state.deptCode) return;
    const range = resolveRange();
    const body = $('workloadBody');
    if (!range) {
      body.innerHTML = '<div class="wl-empty">请选择完整的自定义时间范围</div>';
      return;
    }
    const seq = ++state.sequence;
    state.loading = true;
    body.innerHTML = '<div class="wl-empty">正在加载工作量…</div>';
    const url = `/api/workload/medical-groups?deptCode=${encodeURIComponent(state.deptCode)}` +
      `&startTime=${encodeURIComponent(range[0])}&endTime=${encodeURIComponent(range[1])}`;
    fetch(url)
      .then((r) => r.json().then((data) => ({ ok: r.ok, data })))
      .then(({ ok, data }) => {
        if (seq !== state.sequence) return;
        state.loading = false;
        if (!ok || !data || data.success === false) {
          body.innerHTML = `<div class="wl-empty error">${esc((data && data.error) || '工作量加载失败')}</div>`;
          return;
        }
        state.data = data;
        render(data);
      })
      .catch(() => {
        if (seq !== state.sequence) return;
        state.loading = false;
        body.innerHTML = '<div class="wl-empty error">工作量加载失败，请重试</div>';
      });
  }

  function sortedGroups(groups) {
    const list = (groups || []).slice();
    if (!state.sortKey) return list;
    const key = state.sortKey;
    const dir = state.sortDir;
    list.sort((a, b) => {
      if (key === 'groupName') {
        return String(a.groupName || '').localeCompare(String(b.groupName || ''), 'zh-Hans-CN') * dir;
      }
      const av = (a.counts && a.counts[key]) || 0;
      const bv = (b.counts && b.counts[key]) || 0;
      return (av - bv) * dir;
    });
    return list;
  }

  function sortMark(key) {
    if (state.sortKey !== key) return '';
    return state.sortDir === 1 ? ' ↑' : ' ↓';
  }

  function render(data) {
    const s = data.summary || {};
    const groups = sortedGroups(data.groups);
    const meta = $('workloadMeta');
    if (meta) {
      meta.textContent = `${data.deptCode || ''} · ${periodLabel()} · ${data.startTime || ''} ~ ${data.endTime || ''}`;
    }
    const cards = [
      ['收治总人数', s.admissionCount],
      ['转科总人数', s.transferCount],
      ['出院总人数', s.dischargeCount],
      ['深静脉穿刺', s.deepVenousPunctureCount],
      ['气管插管', s.intubationCount],
      ['纤支镜', s.bronchoscopyCount],
      ['气管切开', s.tracheotomyCount],
      ['CRRT患者', s.crrtPatientCount],
    ].map(([lab, val]) =>
      `<div class="wl-card"><span class="lab">${esc(lab)}</span><span class="val">${Number(val) || 0}</span></div>`
    ).join('');

    const th = (key, label, cls) =>
      `<th class="${cls}${key ? ' sortable' : ''}"${key ? ` data-sort="${key}"` : ''}>${esc(label)}${key ? sortMark(key) : ''}</th>`;

    const rows = groups.map((row) => {
      const c = row.counts || {};
      return `<tr>
        <td class="left">${esc(row.groupName)}</td>
        <td class="num">${Number(c.admissionCount) || 0}</td>
        <td class="num">${Number(c.transferCount) || 0}</td>
        <td class="num">${Number(c.dischargeCount) || 0}</td>
        <td class="num">${Number(c.deepVenousPunctureCount) || 0}</td>
        <td class="num">${Number(c.intubationCount) || 0}</td>
        <td class="num">${Number(c.bronchoscopyCount) || 0}</td>
        <td class="num">${Number(c.tracheotomyCount) || 0}</td>
        <td class="num">${Number(c.crrtPatientCount) || 0}</td>
      </tr>`;
    }).join('');

    const total = `<tr class="wl-total">
      <td class="left">全科室合计</td>
      <td class="num">${Number(s.admissionCount) || 0}</td>
      <td class="num">${Number(s.transferCount) || 0}</td>
      <td class="num">${Number(s.dischargeCount) || 0}</td>
      <td class="num">${Number(s.deepVenousPunctureCount) || 0}</td>
      <td class="num">${Number(s.intubationCount) || 0}</td>
      <td class="num">${Number(s.bronchoscopyCount) || 0}</td>
      <td class="num">${Number(s.tracheotomyCount) || 0}</td>
      <td class="num">${Number(s.crrtPatientCount) || 0}</td>
    </tr>`;

    const pending = (data.pendingNotes || []).length
      ? `<div class="wl-note pending">${esc((data.pendingNotes || []).join('；'))}</div>`
      : '';
    const quality = (data.qualityNotes || []).length
      ? `<div class="wl-note">${esc((data.qualityNotes || []).join(' · '))}</div>`
      : '';

    const empty = groups.length === 0
      ? '<div class="wl-empty">当前周期暂无医疗组工作量数据</div>'
      : `<div class="wl-table-wrap"><table class="wl-table">
          <thead><tr>
            ${th('groupName', '医疗组', 'left')}
            ${th('admissionCount', '收治人数', 'num')}
            ${th('transferCount', '转科人数', 'num')}
            ${th('dischargeCount', '出院人数', 'num')}
            ${th('deepVenousPunctureCount', '深静脉穿刺', 'num')}
            ${th('intubationCount', '气管插管', 'num')}
            ${th('bronchoscopyCount', '纤支镜', 'num')}
            ${th('tracheotomyCount', '气管切开', 'num')}
            ${th('crrtPatientCount', 'CRRT患者', 'num')}
          </tr></thead>
          <tbody>${rows}${total}</tbody>
        </table></div>`;

    $('workloadBody').innerHTML =
      `<div class="wl-cards">${cards}</div>${empty}${pending}${quality}`;

    $('workloadBody').querySelectorAll('th[data-sort]').forEach((el) => {
      el.addEventListener('click', () => {
        const key = el.getAttribute('data-sort');
        if (state.sortKey === key) state.sortDir = state.sortDir === 1 ? -1 : 1;
        else { state.sortKey = key; state.sortDir = key === 'groupName' ? 1 : -1; }
        if (state.data) render(state.data);
      });
    });
  }

  function bindUi() {
    const openBtn = $('btnWorkload');
    if (openBtn) openBtn.addEventListener('click', openPanel);
    const closeBtn = $('workloadClose');
    if (closeBtn) closeBtn.addEventListener('click', closePanel);
    const mask = $('workloadModal');
    if (mask) {
      mask.addEventListener('click', (e) => { if (e.target === mask) closePanel(); });
    }
    const refresh = $('workloadRefresh');
    if (refresh) refresh.addEventListener('click', load);

    const seg = $('workloadPeriod');
    if (seg) {
      seg.addEventListener('click', (e) => {
        const btn = e.target.closest('button[data-period]');
        if (!btn) return;
        state.period = btn.getAttribute('data-period');
        seg.querySelectorAll('button').forEach((b) => b.classList.toggle('active', b === btn));
        const custom = $('workloadCustomRange');
        if (custom) custom.hidden = state.period !== 'custom';
        if (state.period !== 'custom') load();
        else if ($('workloadStart').value && $('workloadEnd').value) load();
      });
    }
    ['workloadStart', 'workloadEnd'].forEach((id) => {
      const el = $(id);
      if (el) el.addEventListener('change', () => {
        if (state.period === 'custom') load();
      });
    });

    // 初始化自定义日期默认本月
    const now = new Date();
    const s = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(1)}`;
    const e = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
    if ($('workloadStart')) $('workloadStart').value = s;
    if ($('workloadEnd')) $('workloadEnd').value = e;
  }

  // 与 overview.js 约定：window.__overviewDeptCode 由 overview 写入；
  // 同时监听 message 以独立工作。
  function currentDept() {
    if (window.__overviewDeptCode) return window.__overviewDeptCode;
    return state.deptCode;
  }

  // 轮询读取 overview 状态（避免改 overview.js 核心逻辑过多）
  setInterval(() => {
    const d = currentDept();
    if (d && d !== state.deptCode) state.deptCode = d;
  }, 500);

  function onMessage(event) {
    // origin 校验与 overview 保持一致：白名单为空则放行（联调）
    const data = event.data;
    if (!data || data.type !== 'SmartCare') return;
    const patient = data.patient || {};
    const code = String(patient.deptCode || patient.deptCode2 || '').trim();
    if (code) setDeptCode(code);
  }

  window.addEventListener('message', onMessage);
  document.addEventListener('DOMContentLoaded', bindUi);
  if (document.readyState !== 'loading') bindUi();

  // 导出给 overview.js / group-settings.js 调用
  window.workloadPanel = {
    setDeptCode,
    open: openPanel,
    refresh: load,
    getDeptCode: () => state.deptCode || window.__overviewDeptCode || '',
  };
})();
