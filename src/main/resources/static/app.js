/* 公共前端脚本 */
const $ = (sel, root = document) => root.querySelector(sel);
const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

function esc(v) {
  if (v === null || v === undefined) return '';
  return String(v)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

async function api(path, options = {}) {
  const opts = Object.assign({ headers: {} }, options);
  if (opts.body && !(opts.body instanceof FormData) && typeof opts.body !== 'string') {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(opts.body);
  }
  let res;
  try {
    res = await fetch(path, opts);
  } catch (e) {
    if (e && e.name === 'AbortError') throw e;
    throw new Error('网络请求失败：' + e.message);
  }
  let data;
  try {
    data = await res.json();
  } catch (e) {
    throw new Error('服务返回异常（HTTP ' + res.status + '）');
  }
  if (!res.ok) {
    throw new Error(data.message || ('请求失败（HTTP ' + res.status + '）'));
  }
  if (data.code !== 0) {
    throw new Error(data.message || '请求失败');
  }
  return data.data;
}

function uploadFiles(url, files, extraFields = {}, signal) {
  const fd = new FormData();
  for (const f of files) fd.append('files', f);
  for (const [k, v] of Object.entries(extraFields)) fd.append(k, v);
  return api(url, { method: 'POST', body: fd, signal });
}

function formatTime(s) {
  if (!s) return '-';
  return String(s).replace('T', ' ').replace(/\.\d+$/, '');
}

const TASK_STATUS = {
  CREATED: ['待批改', 'gray'],
  GRADING: ['批改中', 'info'],
  GRADED: ['批改完成', 'success'],
  PARTIAL_SUCCESS: ['部分成功', 'warning'],
  FAILED: ['批改失败', 'danger'],
  CANCELLED: ['已终止', 'danger']
};
const PAPER_STATUS = {
  NONE: ['未上传', 'gray'],
  ANALYZING: ['分析中', 'info'],
  DONE: ['分析完成', 'success'],
  FAILED: ['分析失败', 'danger'],
  CANCELLED: ['已终止', 'danger']
};
const GROUP_STATUS = {
  PENDING: ['排队中', 'gray'],
  GRADING: ['批改中', 'info'],
  GRADED: ['已完成', 'success'],
  FAILED: ['失败', 'danger'],
  CANCELLED: ['已终止', 'danger']
};
const VERDICT_CLASS = {
  '正确': 'success',
  '部分正确': 'warning',
  '错误': 'danger',
  '未作答': 'gray'
};
const VERDICTS = ['正确', '部分正确', '错误', '未作答'];

function badge(text, cls) {
  return `<span class="badge ${cls || ''}">${esc(text)}</span>`;
}

function taskStatusBadge(status) {
  const [label, cls] = TASK_STATUS[status] || [status || '-', 'gray'];
  return badge(label, cls);
}
function paperStatusBadge(status) {
  const [label, cls] = PAPER_STATUS[status] || [status || '-', 'gray'];
  return badge(label, cls);
}
function groupStatusBadge(status) {
  const [label, cls] = GROUP_STATUS[status] || [status || '-', 'gray'];
  return badge(label, cls);
}
function verdictBadge(verdict) {
  return badge(verdict || '-', VERDICT_CLASS[verdict] || 'gray');
}

function toast(msg, type = '') {
  let el = $('#toast');
  if (!el) {
    el = document.createElement('div');
    el.id = 'toast';
    el.className = 'toast';
    document.body.appendChild(el);
  }
  el.textContent = msg;
  el.className = 'toast show ' + type;
  clearTimeout(el._timer);
  el._timer = setTimeout(() => { el.className = 'toast ' + type; }, 3200);
}

function ensureLightbox() {
  if ($('#lightbox')) return;
  const lb = document.createElement('div');
  lb.id = 'lightbox';
  lb.className = 'lightbox';
  lb.innerHTML = '<img alt="">';
  lb.addEventListener('click', () => lb.classList.remove('show'));
  document.body.appendChild(lb);
}
function bindZoomImages(root = document) {
  ensureLightbox();
  $$('img.zoomable', root).forEach(img => {
    img.addEventListener('click', () => {
      const lb = $('#lightbox');
      $('img', lb).src = img.src;
      lb.classList.add('show');
    });
  });
}

function getQueryId() {
  const p = new URLSearchParams(location.search);
  return p.get('id');
}

function formatBytes(n) {
  if (!n) return '0 B';
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1024 / 1024).toFixed(1) + ' MB';
}

function setBusy(btn, busy, busyText) {
  if (!btn) return;
  if (busy) {
    btn._text = btn.textContent;
    btn.disabled = true;
    btn.innerHTML = '<span class="spinner"></span> ' + esc(busyText || '处理中...');
  } else {
    btn.disabled = false;
    if (btn._text) btn.textContent = btn._text;
  }
}

function formatDuration(ms) {
  if (ms === null || ms === undefined) return '-';
  const n = Number(ms);
  if (!Number.isFinite(n) || n < 0) return '-';
  if (n < 1000) return n + ' ms';
  if (n < 60000) return (n / 1000).toFixed(1) + ' s';
  const minutes = Math.floor(n / 60000);
  const seconds = Math.round((n % 60000) / 1000);
  return minutes + ' 分 ' + seconds + ' 秒';
}

function formatTokens(n) {
  if (n === null || n === undefined) return '0';
  return Number(n).toLocaleString('zh-CN');
}

function formatCost(cost) {
  const n = Number(cost || 0);
  if (!Number.isFinite(n)) return '¥0.0000';
  return '¥' + n.toFixed(4);
}
