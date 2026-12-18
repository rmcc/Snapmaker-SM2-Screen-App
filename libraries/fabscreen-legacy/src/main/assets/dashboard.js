const $ = id => document.getElementById(id);
const motionEls = document.querySelectorAll('.motion');
const workType = Number(window.SM_WORKTYPE || 0);

let currentStep = 10, encLed = 0, encFan = 0, purOn = false, crosshairOn = false, weakBeamOn = false, safeLaserPower = null, isHighPowerLaser = false;
let manualAuthOpen = false, wasUnauth = false;
let polling = false, addonPolling = false;
let cachedFiles = [], cmdHistory = [], cmdIdx = -1;
const lastCache = {};

$('activeTool').textContent = ['Unknown', '3D Printing (FDM)', 'Laser', 'CNC'][workType] || 'Unknown';
if (workType !== 1) document.body.classList.add('not-fdm');
if (workType === 2) document.body.classList.add('is-laser');

function setTxt(id, val) {
  if (lastCache[id] !== val) {
    lastCache[id] = val;
    $(id).textContent = val;
  }
}

function setGauge(ringId, actId, tgtId, act, tgt, maxVal) {
  const actStr = act.toFixed(1) + ' °C';
  const tgtStr = '/ ' + tgt + ' °C';
  setTxt(actId, actStr);
  setTxt(tgtId, tgtStr);
  const pct = Math.max(0, Math.min(100, (act / (tgt > 0 ? tgt : maxVal)) * 100)).toFixed(1);
  const color = tgt > 0 ? (Math.abs(act - tgt) <= 2 ? '#2e7d32' : '#ef6c00') : '#1976d2';
  const key = pct + '|' + color;
  if (lastCache[ringId] !== key) {
    lastCache[ringId] = key;
    const el = $(ringId);
    el.style.setProperty('--p', pct);
    el.style.setProperty('--c', color);
  }
}

function switchTab(name) {
  document.querySelectorAll('.tab').forEach(b => b.classList.remove('active'));
  document.querySelectorAll('.pane').forEach(p => p.classList.remove('active'));
  $('tabBtn' + name.charAt(0).toUpperCase() + name.slice(1)).classList.add('active');
  $('tab-' + name).classList.add('active');
}

function setStep(val) {
  currentStep = val;
  document.querySelectorAll('.step-btn').forEach(b => {
    b.classList.toggle('active', parseFloat(b.dataset.v) === val);
  });
}

function logTerm(msg, cls = '') {
  const box = $('termLog');
  const div = document.createElement('div');
  div.className = 'term-line ' + cls;
  div.textContent = '[' + new Date().toTimeString().slice(0, 8) + '] ' + msg;
  box.appendChild(div);
  if (box.children.length > 250) box.removeChild(box.firstChild);
  box.scrollTop = box.scrollHeight;
}

function handleTermKey(e) {
  if (e.key === 'Enter') {
    sendGcode();
  } else if (e.key === 'ArrowUp' && cmdHistory.length) {
    e.preventDefault();
    cmdIdx = Math.min(cmdIdx + 1, cmdHistory.length - 1);
    $('gcodeIn').value = cmdHistory[cmdIdx];
  } else if (e.key === 'ArrowDown') {
    e.preventDefault();
    cmdIdx = Math.max(cmdIdx - 1, -1);
    $('gcodeIn').value = cmdIdx >= 0 ? cmdHistory[cmdIdx] : '';
  }
}

const genKey = () => 'web-' + Math.random().toString(36).slice(2, 10) + Math.random().toString(36).slice(2, 10);
const getApiKey = () => {
  let k = localStorage.getItem('sm_api_key');
  if (!k) { k = genKey(); localStorage.setItem('sm_api_key', k); }
  return k;
};
$('apiKeyIn').value = getApiKey();

function toggleAuthBox() {
  manualAuthOpen = !manualAuthOpen;
  $('authBar').style.display = manualAuthOpen ? 'flex' : 'none';
}

function refreshAll() { poll(); pollAddons(); loadFiles(); }

function saveApiKey() {
  const v = $('apiKeyIn').value.trim();
  if (!v) return;
  localStorage.setItem('sm_api_key', v);
  manualAuthOpen = false;
  if (ws) ws.close();
  connectWs();
  refreshAll();
}

function regenApiKey() {
  const k = genKey();
  $('apiKeyIn').value = k;
  localStorage.setItem('sm_api_key', k);
  if (ws) ws.close();
  connectWs();
  refreshAll();
}

const fmtTime = s => {
  if (s == null || s < 0) return '--:--';
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = Math.floor(s % 60);
  return (h > 0 ? h + ':' : '') + String(m).padStart(2, '0') + ':' + String(sec).padStart(2, '0');
};

const fmtSize = b => b == null ? '' : (b < 1024 ? b + ' B' : (b < 1048576 ? (b / 1024).toFixed(1) + ' KB' : (b / 1048576).toFixed(1) + ' MB'));

async function api(url, method = 'GET', body = null) {
  const opts = { method, headers: { 'X-Api-Key': getApiKey() } };
  if (body instanceof FormData) opts.body = body;
  else if (body) {
    opts.headers['Content-Type'] = 'application/json';
    opts.body = JSON.stringify(body);
  }
  const r = await fetch(url, opts);
  if (r.status === 401 || r.status === 403) {
    wasUnauth = true;
    $('authBar').style.display = 'flex';
    const b = $('stateBadge');
    b.textContent = 'UNAUTH';
    b.className = 'pill paused';
    setTxt('stText', 'Unauthorized');
    throw new Error('Unauthorized');
  }
  if (!r.ok) {
    let errMsg = 'HTTP ' + r.status;
    try { const d = await r.json(); if (d && d.error) errMsg = d.error; } catch (e) {}
    throw new Error(errMsg);
  }
  if (!manualAuthOpen) $('authBar').style.display = 'none';
  if (wasUnauth) { wasUnauth = false; loadFiles(); pollAddons(); }
  return r.status === 204 || !(r.headers.get('content-type') || '').includes('json') ? null : r.json();
}

async function gcode(cmd) {
  try {
    await api('/api/printer/command', 'POST', { commands: [cmd] });
  } catch (e) {
    logTerm('Err: ' + e.message, 'err');
  }
}

async function sendGcode() {
  const c = $('gcodeIn').value.trim();
  if (!c) return;
  if (cmdHistory[0] !== c) cmdHistory.unshift(c);
  if (cmdHistory.length > 50) cmdHistory.pop();
  cmdIdx = -1;
  $('gcodeIn').value = '';
  if (!ws || ws.readyState !== WebSocket.OPEN) logTerm('Send: ' + c);
  await gcode(c);
}

async function jobCmd(command, action) {
  try {
    await api('/api/job', 'POST', action ? { command, action } : { command });
    poll();
  } catch (e) {
    alert(e.message);
  }
}

async function setTool(idx, t) {
  await api('/api/printer/tool', 'POST', { command: 'target', targets: { ['tool' + idx]: t } });
  poll();
}

async function setBed(target) {
  await api('/api/printer/bed', 'POST', { command: 'target', target });
  poll();
}

async function presetTemp(nozzle, bed) {
  $('inT0').value = nozzle;
  $('inBed').value = bed;
  await Promise.all([setTool(0, nozzle), setBed(bed)]);
}

const selectTool = tool => api('/api/printer/tool', 'POST', { command: 'select', tool });
const extrude = amount => api('/api/printer/tool', 'POST', { command: 'extrude', amount });
const home = axes => api('/api/printer/printhead', 'POST', { command: 'home', axes });

function jog(d) {
  const p = { command: 'jog' };
  for (const k in d) p[k] = d[k] * currentStep;
  return api('/api/printer/printhead', 'POST', p);
}

async function postAddon(payload) {
  await api('/api/snapmaker/addons', 'POST', payload);
  pollAddons();
}
const toggleEncLed = () => postAddon({ enclosureLed: encLed > 0 ? 0 : 100 });
const toggleEncFan = () => postAddon({ enclosureFan: encFan > 0 ? 0 : 100 });
const togglePurifier = () => postAddon({ airPurifierOn: !purOn });

async function setLaserPower(power) {
  const p = Math.max(0, Math.min(100, power));
  await api('/api/snapmaker/addons', 'POST', { laserPower: p });
  pollAddons();
}

async function toggleCrosshair() {
  crosshairOn = !crosshairOn;
  $('btnCrosshair').textContent = 'Crosshair: ' + (crosshairOn ? 'ON' : 'OFF');
  $('btnCrosshair').className = crosshairOn ? 'motion btn-pri btn-sm' : 'motion btn-sm';
  await api('/api/snapmaker/addons', 'POST', { laserCrosshair: crosshairOn });
}

async function toggleWeakBeam() {
  weakBeamOn = !weakBeamOn;
  const p = Number(safeLaserPower || 0.5);
  $('btnWeakBeam').textContent = p + '% Dot: ' + (weakBeamOn ? 'ON' : 'OFF');
  $('btnWeakBeam').className = weakBeamOn ? 'motion btn-pri btn-sm' : 'motion btn-sm';
  const onCmd = isHighPowerLaser ? ('M3 P' + p) : ('M3 P' + p + ' S' + +(p * 2.55).toFixed(2));
  await gcode(weakBeamOn ? onCmd : 'M5');
}

async function setOrigin(op) {
  try {
    await postAddon({ origin: op });
  } catch (e) {
    if (e.message === 'Machine is not homed') {
      if (confirm('Machine is not homed. Home now?')) {
        try {
          await home(['x', 'y', 'z']);
          await postAddon({ origin: op });
        } catch (err) { alert(err.message); }
      }
    } else {
      alert(e.message);
    }
  }
}

async function printFile(n) {
  if (workType === 2) {
    const choice = prompt('Start ' + n + ':\n1 = Auto-measure thickness\n2 = Manual thickness\n3 = Configure on touchscreen', '3');
    if (!choice) return;
    try {
      if (choice === '1') {
        const a = await api('/api/snapmaker/addons');
        const m = await api('/api/request_Laser_Material_Thickness?x=' + a.measureX + '&y=' + a.measureY + '&feedRate=3000');
        if (!m || !m.status) { alert('Thickness measurement failed'); return; }
        await api('/api/files/local/' + encodeURIComponent(n), 'POST', { command: 'select', print: true, laserMode: 'manual', thickness: m.thickness });
      } else if (choice === '2') {
        const t = prompt('Material thickness (mm):', '3.0');
        if (t === null) return;
        await api('/api/files/local/' + encodeURIComponent(n), 'POST', { command: 'select', print: true, laserMode: 'manual', thickness: parseFloat(t) || 0 });
      } else {
        await api('/api/files/local/' + encodeURIComponent(n), 'POST', { command: 'select', print: true, laserMode: 'screen' });
      }
    } catch (e) {
      alert(e.message);
    }
    poll();
    return;
  }
  if (confirm('Start printing ' + n + '?')) {
    await api('/api/files/local/' + encodeURIComponent(n), 'POST', { command: 'select', print: true });
    poll();
  }
}

async function delFile(n) {
  if (confirm('Delete ' + n + '?')) {
    await api('/api/files/local/' + encodeURIComponent(n), 'DELETE');
    delete thumbCache[n];
    loadFiles();
  }
}

function mkBtn(cls, txt, fn) {
  const b = document.createElement('button');
  b.className = cls;
  b.textContent = txt;
  b.onclick = fn;
  return b;
}

const thumbCache = {};
let lastJobThumb = null;
function getThumbUrl(name) {
  if (!(name in thumbCache)) {
    thumbCache[name] = fetch('/api/files/local/' + encodeURIComponent(name) + '/thumbnail', {
      headers: { 'X-Api-Key': getApiKey() }
    }).then(r => r.ok ? r.blob().then(b => URL.createObjectURL(b)) : null).catch(() => null);
  }
  return thumbCache[name];
}
let hoveredFile = null;
async function showThumb(e, name) {
  hoveredFile = name;
  const tip = $('thumbTip'), img = $('thumbImg');
  const rect = e.currentTarget.getBoundingClientRect();
  const url = await getThumbUrl(name);
  if (hoveredFile !== name || !url) { if (hoveredFile === name) tip.style.display = 'none'; return; }
  img.src = url;
  if (window.innerWidth <= 820) {
    tip.style.left = Math.max(8, Math.min(window.innerWidth - 200, rect.left)) + 'px';
    tip.style.top = Math.min(window.innerHeight - 200, rect.bottom + 4) + 'px';
  } else {
    tip.style.left = Math.min(window.innerWidth - 200, rect.right + 8) + 'px';
    tip.style.top = Math.max(8, Math.min(window.innerHeight - 200, rect.top)) + 'px';
  }
  tip.style.display = 'block';
}
function hideThumb() { hoveredFile = null; $('thumbTip').style.display = 'none'; }

function renderFiles() {
  const q = $('fileFilter').value.toLowerCase();
  const list = $('fileList');
  const filtered = cachedFiles.filter(f => f.name.toLowerCase().includes(q));
  if (!filtered.length) {
    list.innerHTML = '<div class="muted">No matching files.</div>';
    return;
  }
  const frag = document.createDocumentFragment();
  for (const f of filtered) {
    const row = document.createElement('div');
    row.className = 'file-row';
    row.onmouseenter = e => { if (window.innerWidth > 820) showThumb(e, f.name); };
    row.onmouseleave = hideThumb;
    const info = document.createElement('div');
    info.className = 'file-info';
    info.onclick = e => { e.stopPropagation(); hoveredFile === f.name ? hideThumb() : showThumb({ currentTarget: row }, f.name); };
    const nm = document.createElement('span');
    nm.className = 'file-name';
    nm.title = f.name;
    nm.textContent = f.name;
    const sz = document.createElement('span');
    sz.className = 'file-sz';
    sz.textContent = fmtSize(f.size);
    info.append(nm, sz);
    row.append(info, mkBtn('btn-pri btn-xs', 'Print', () => printFile(f.name)), mkBtn('btn-danger btn-xs', 'Del', () => delFile(f.name)));
    frag.appendChild(row);
  }
  list.innerHTML = '';
  list.appendChild(frag);
}

async function loadFiles() {
  try {
    const d = await api('/api/files/local');
    cachedFiles = d.files || [];
    renderFiles();
  } catch (e) {}
}

async function pollAddons() {
  if (document.hidden || addonPolling) return;
  addonPolling = true;
  try {
    const a = await api('/api/snapmaker/addons');
    if (a.enclosureReady) {
      $('encRow').classList.remove('hide');
      encLed = a.enclosureLed;
      $('btnEncLed').textContent = encLed > 0 ? 'ON' : 'OFF';
      $('btnEncLed').className = encLed > 0 ? 'btn-pri btn-sm' : 'btn-sm';
      encFan = a.enclosureFan;
      $('btnEncFan').textContent = encFan > 0 ? (encFan === 100 ? 'ON' : encFan + '%') : 'OFF';
      $('btnEncFan').className = encFan > 0 ? 'btn-pri btn-sm' : 'btn-sm';
    }
    if (a.airPurifierReady) {
      $('purRow').classList.remove('hide');
      purOn = a.airPurifierOn;
      $('btnPur').textContent = purOn ? 'ON' : 'OFF';
      $('btnPur').className = purOn ? 'btn-pri btn-sm' : 'btn-sm';
    }
    if (a.isLaser) {
      $('btnCrosshair').classList.toggle('hide', !a.hasCrosshair);
      isHighPowerLaser = !!a.isHighPowerLaser;
      if (a.safeLaserPower != null && a.safeLaserPower !== safeLaserPower) {
        safeLaserPower = a.safeLaserPower;
        $('btnWeakBeam').textContent = safeLaserPower + '% Dot: ' + (weakBeamOn ? 'ON' : 'OFF');
      }
      setTxt('laserPwrVal', Number(a.laserPower || 0).toFixed(1) + ' %');
      setTxt('laserSpdVal', Math.round(a.feedRate || 0) + ' mm/m');
      const err = a.laserErrorState || 0;
      setTxt('laserErrVal', err === 0 ? 'OK' : 'ERR (' + err + ')');
    }
    if (workType !== 1 && a.x != null) {
      const fmtCoord = (axis, off) => {
        const work = Number(a[axis.toLowerCase()]);
        const o = Number(off || 0);
        setTxt('posAbs' + axis, (work - o).toFixed(2));
        setTxt('posJob' + axis, Math.abs(o) > 0.001 ? 'Job: ' + work.toFixed(2) : '');
      };
      fmtCoord('X', a.offsetX);
      fmtCoord('Y', a.offsetY);
      fmtCoord('Z', a.offsetZ);

      const hasB = a.b != null;
      $('boxPosB').classList.toggle('hide', !hasB);
      if (hasB) setTxt('posAbsB', Number(a.b).toFixed(2) + '°');
    }
  } catch (e) {} finally {
    addonPolling = false;
  }
}

async function poll() {
  if (document.hidden || polling) return;
  polling = true;
  try {
    const [p, j] = await Promise.all([api('/api/printer'), api('/api/job')]);
    const st = p.state.text, f = p.state.flags, b = $('stateBadge');
    const cls = 'pill ' + (f.error ? 'error' : (f.paused ? 'paused' : (f.printing ? 'printing' : '')));
    if (b.className !== cls) b.className = cls;
    setTxt('stateBadge', st.toUpperCase());
    setTxt('stText', st);

    $('btnPause').disabled = !f.printing;
    $('btnResume').disabled = !f.paused;
    $('btnCancel').disabled = !(f.printing || f.paused);
    for (const el of motionEls) el.disabled = f.printing;

    if (workType === 1 && p.temperature) {
      const t = p.temperature;
      setGauge('ringT0', 't0Act', 't0Tgt', t.tool0.actual, t.tool0.target, 300);
      if (t.tool1) {
        $('rowT1').classList.remove('hide');
        $('extTool').classList.remove('hide');
        setGauge('ringT1', 't1Act', 't1Tgt', t.tool1.actual, t.tool1.target, 300);
      }
      setGauge('ringBed', 'bedAct', 'bedTgt', t.bed.actual, t.bed.target, 110);
    }

    const active = f.printing || f.paused;
    const jName = active && j.job.file.name ? j.job.file.name : null;
    setTxt('jobFile', jName || 'None');
    if (lastJobThumb !== jName) {
      lastJobThumb = jName;
      const jt = $('jobThumb');
      if (!jName) {
        jt.classList.add('hide');
        jt.removeAttribute('src');
      } else {
        getThumbUrl(jName).then(url => {
          if (lastJobThumb === jName && url) { jt.src = url; jt.classList.remove('hide'); }
          else { jt.classList.add('hide'); }
        });
      }
    }
    const pct = active && j.progress.completion != null ? j.progress.completion : 0;
    const pctStr = pct.toFixed(1) + '%';
    if (lastCache.progPct !== pctStr) {
      $('progBar').style.width = pctStr;
      setTxt('progPct', pctStr);
      setTxt('dashPct', pctStr);
    }
    const elStr = active ? fmtTime(j.progress.printTime) : '00:00';
    const remStr = active ? fmtTime(j.progress.printTimeLeft) : '--:--';
    setTxt('timeEl', elStr);
    setTxt('dashEl', elStr);
    setTxt('timeRem', remStr);
    setTxt('dashRem', remStr);
    if (workType !== 1) pollAddons();
  } catch (e) {
    if (e.message !== 'Unauthorized') {
      const b = $('stateBadge');
      b.className = 'pill error';
      setTxt('stateBadge', 'OFFLINE');
      setTxt('stText', 'Offline');
      setTxt('dashZ', '-- mm');
    }
  } finally {
    polling = false;
  }
}

const dz = $('dropZone');
dz.addEventListener('dragover', e => { e.preventDefault(); dz.classList.add('dragover'); });
dz.addEventListener('dragleave', () => dz.classList.remove('dragover'));
dz.addEventListener('drop', e => {
  e.preventDefault();
  dz.classList.remove('dragover');
  if (e.dataTransfer.files.length) uploadFiles(e.dataTransfer.files);
});

async function uploadFiles(files) {
  const st = $('uploadStatus'), autoPrint = $('chkAutoPrint').checked;
  st.classList.remove('hide');
  let lastFile = null;
  for (const file of files) {
    st.textContent = 'Uploading ' + file.name + '...';
    const fd = new FormData();
    fd.append('file', file, file.name);
    try {
      await api('/api/files/local', 'POST', fd);
      delete thumbCache[file.name];
      lastFile = file.name;
      st.textContent = 'Uploaded ' + file.name;
    } catch (e) {
      st.textContent = 'Upload failed (' + file.name + '): ' + e.message;
      return;
    }
  }
  await loadFiles();
  if (autoPrint && lastFile) {
    if (workType === 2) {
      st.classList.add('hide');
      await printFile(lastFile);
      return;
    }
    st.textContent = 'Starting ' + lastFile + '...';
    await api('/api/files/local/' + encodeURIComponent(lastFile), 'POST', { command: 'select', print: true });
    poll();
  }
  setTimeout(() => st.classList.add('hide'), 3000);
}

document.addEventListener('visibilitychange', () => {
  if (!document.hidden) { connectWs(); poll(); pollAddons(); }
});
document.addEventListener('click', hideThumb);

let ws = null, wsTimer = null;

function connectWs() {
  if (document.hidden) return;
  if (ws && (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING)) return;
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  ws = new WebSocket(proto + '//' + location.host + '/sockjs/websocket');

  ws.onopen = () => {
    ws.send(JSON.stringify({ auth: 'snapmaker:' + getApiKey() }));
  };

  ws.onmessage = ev => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.connected && msg.connected.user) {
        logTerm('Connected to serial stream.', 'sys');
      }
      if (msg.current && Array.isArray(msg.current.logs)) {
        for (const line of msg.current.logs) {
          logTerm(line, line.includes('Error') ? 'err' : (line.startsWith('Send:') ? 'sys' : ''));
        }
      }
      if (msg.current && msg.current.currentZ != null) {
        setTxt('dashZ', Number(msg.current.currentZ).toFixed(2) + ' mm');
      }
    } catch (e) {}
  };

  ws.onclose = () => {
    ws = null;
    clearTimeout(wsTimer);
    wsTimer = setTimeout(connectWs, 3000);
  };

  ws.onerror = () => {
    if (ws) ws.close();
  };
}

connectWs();
if (window.innerWidth <= 820) {
  document.querySelectorAll('.sidebar .panel').forEach((p, i) => { if (i > 0) p.classList.add('collapsed'); });
}
refreshAll();
setInterval(poll, 1500);
setInterval(pollAddons, 5000);
