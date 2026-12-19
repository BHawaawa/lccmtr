'use strict';
const element = id => document.getElementById(id);
const canvas = element('map');
const ctx = canvas.getContext('2d');
let tracks = [], trains = [], platforms = [], selected = '', view = {x: 0, z: 0, scale: 1};
let routes = [], stopOrder = [], savingRoute = false;
let width = 0, height = 0, drag = null, revision = 0, sending = false, admin = false;
let shuntBranches = [], loadingBranches = false, branchVersion = 0;
let shuntPlan = null, loadingPlan = false, planVersion = 0;
let mapDispatching = false, hover = null;
const trackById = new Map();

let stations = [], depots = [], group = 'stations';
const platformById = new Map();
function catalog() {
  const rows = group === 'routes' ? routes : group === 'depots' ? depots : stations;
  const query = element('facility-search').value.trim().toLowerCase();
  const list = element('facilities'); list.replaceChildren();
  const matches = rows.filter(row => `${row.name} ${row.id}`.toLowerCase().includes(query));
  for (const row of matches) {
    const button = document.createElement('button');
    const name = document.createElement('strong'), sub = document.createElement('small');
    name.textContent = (row.name || row.id).replaceAll('|',' ');
    sub.textContent = group === 'routes' ? `${row.stops.length} 个停站` : group === 'depots' ? `${row.children} 条存车线` : `${row.children} 个站台 · 收费区 ${row.zone}`;
    button.append(name,sub); list.append(button);
    button.onclick = () => {
      const locations = row.stops ? row.stops.map(stop => platformById.get(stop.platform)).filter(Boolean) : [{x:row.x1,z:row.z1},{x:row.x2,z:row.z2}];
      if (!locations.length) return;
      const xs = locations.map(p => p.x), zs = locations.map(p => p.z);
      const left = Math.min(...xs), right = Math.max(...xs), top = Math.min(...zs), bottom = Math.max(...zs);
      following = false; view.scale = Math.min(8,(width*.5)/Math.max(10,right-left),(height*.7)/Math.max(10,bottom-top));
      view.x=(left+right)/2 - width*.12/view.scale; view.z=(top+bottom)/2; draw();
    };
  }
  element('facility-count').textContent = `${matches.length} ${group === 'stations' ? '个车站' : group === 'routes' ? '条路线' : '个车厂'}`;
}
for (const tab of document.querySelectorAll('[data-group]')) tab.onclick = () => {
  group = tab.dataset.group;
  for (const item of document.querySelectorAll('[data-group]')) item.setAttribute('aria-pressed',String(item===tab));
  catalog();
};
element('facility-search').oninput = catalog;
window.addEventListener('keydown',e => { if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase()==='k') { e.preventDefault(); element('facility-search').focus(); } });
for (const [button,panel] of [['operations','operations-panel'],['layers','layer-menu']]) element(button).onclick = () => {
  const target = element(panel); target.hidden = !target.hidden; element(button).setAttribute('aria-expanded',String(!target.hidden));
};
for (const [key,factor] of [['zoom-in',1.5],['zoom-out',1/1.5]]) element(key).onclick = () => {view.scale = Math.max(.00001,Math.min(24,view.scale*factor)); draw();};
for (const key of ['show-area','show-track']) element(key).onchange = draw;
function status(message, error = false) {
  element('status').textContent = message;
  element('status').dataset.error = error;
}

function screenX(x) { return (x - view.x) * view.scale + width / 2; }
function screenY(z) { return (z - view.z) * view.scale + height / 2; }

function resize() {
  const ratio = devicePixelRatio || 1;
  width = canvas.clientWidth;
  height = canvas.clientHeight;
  canvas.width = Math.round(width * ratio);
  canvas.height = Math.round(height * ratio);
  ctx.setTransform(ratio, 0, 0, ratio, 0, 0);
  draw();
}

let animation = 0, interval = 550, lastArrival = 0, playback = 0, lastDraw = 0, followDraw = 0;
const samples = [];
const motionByTrain = new Map();
const MOTION_BUFFER_MS = 300;
const MOTION_HISTORY = 12;
function clonePosition(train) {
  return {
    x: Number(train.x) || 0,
    z: Number(train.z) || 0,
    cars: Array.isArray(train.cars) ? train.cars.map(car => ({
      x1: Number(car.x1) || 0, z1: Number(car.z1) || 0,
      x2: Number(car.x2) || 0, z2: Number(car.z2) || 0,
    })) : [],
  };
}
function interpolatePosition(prior, next, amount) {
  const lerp = (from, to) => from + (to - from) * amount;
  if (!prior || !next || prior.cars.length !== next.cars.length) return clonePosition(next || prior);
  return {
    x: lerp(prior.x, next.x), z: lerp(prior.z, next.z),
    cars: next.cars.map((car, index) => {
      const old = prior.cars[index];
      return {x1: lerp(old.x1, car.x1), z1: lerp(old.z1, car.z1), x2: lerp(old.x2, car.x2), z2: lerp(old.z2, car.z2)};
    }),
  };
}
function resetMotion() {
  cancelAnimationFrame(animation);
  animation = 0;
  samples.length = 0;
  motionByTrain.clear();
  followDraw = 0;
  interval = 550;
  lastArrival = lastDraw = playback = 0;
}
function samplePosition(id, at) {
  if (!samples.length) return null;
  if (samples.length === 1 || at <= samples[0].time) return samples[0].rows.get(id) ? clonePosition(samples[0].rows.get(id)) : null;
  for (let index = 1; index < samples.length; index++) {
    const prior = samples[index - 1].rows.get(id), next = samples[index].rows.get(id);
    if (!prior && !next) continue;
    if (!prior) return clonePosition(next);
    if (!next || samples[index].time >= at) {
      const span = Math.max(1, samples[index].time - samples[index - 1].time);
      const amount = Math.max(0, Math.min(1, (at - samples[index - 1].time) / span));
      const distance = Math.hypot(prior.x - next.x, prior.z - next.z);
      if (distance >= 100 || prior.cars.length !== next.cars.length) return clonePosition(next);
      return interpolatePosition(prior, next, amount);
    }
  }
  const latest = samples.at(-1).rows.get(id);
  return latest ? clonePosition(latest) : null;
}
function smoothMotion(state, target, now) {
  if (!target) return state.position;
  if (!state.position || state.position.cars.length !== target.cars.length) {
    state.position = target;
    return state.position;
  }
  const dt = Math.max(0, Math.min(100, now - (state.lastDraw || now)));
  const distance = Math.hypot(state.position.x - target.x, state.position.z - target.z);
  // Keep normal updates fluid while allowing a bounded catch-up after a delayed packet.
  const duration = distance > 40 ? 190 : 85;
  const amount = 1 - Math.exp(-dt / duration);
  state.position = interpolatePosition(state.position, target, amount);
  return state.position;
}
function advance(now) {
  if (!samples.length) return;
  const latest = samples.at(-1).time;
  const delta = Math.max(0, now - lastDraw);
  const targetPlayback = latest - MOTION_BUFFER_MS;
  const error = targetPlayback - playback;
  const rate = Math.max(.82, Math.min(1.18, 1 + error / 1800));
  playback += Math.min(Math.max(0, delta * rate), Math.max(0, error + MOTION_BUFFER_MS));
  // On a quiet connection, keep the animation clock close to the newest known sample.
  if (latest - playback < -MOTION_BUFFER_MS) playback = targetPlayback;
  lastDraw = now;
  while (samples.length > 2 && samples[1].time <= playback - MOTION_BUFFER_MS) samples.shift();
  for (const row of trains) {
    const state = motionByTrain.get(row.id) || {position: clonePosition(row), lastDraw: now, missingSince: 0};
    const target = samplePosition(row.id, playback) || clonePosition(row);
    smoothMotion(state, target, now);
    state.lastDraw = now;
    state.missingSince = 0;
    motionByTrain.set(row.id, state);
  }
}
function displayed(train) {
  const state = motionByTrain.get(train.id);
  if (!state?.position) return train;
  return {...train, x: state.position.x, z: state.position.z, cars: state.position.cars};
}
function shouldAnimate() {
  const latest = samples.at(-1)?.time;
  const pendingMotion = Number.isFinite(latest) && playback < latest - MOTION_BUFFER_MS - 1;
  return pendingMotion || Boolean(selected || hover || mapDispatching || shuntBranches.length);
}
function ensureAnimation() {
  if (!animation && shouldAnimate()) animation = requestAnimationFrame(animate);
}
function animate(now) {
  animation = 0;
  draw(now);
  ensureAnimation();
}
function updatePositions(batch, time = Date.now()) {
  const now = performance.now();
  const previousTime = samples.at(-1)?.time;
  const gap = previousTime == null ? 0 : time - previousTime;
  if (gap <= 0 || gap > 5000 || now - lastArrival > 5000) {
    samples.length = 0;
    playback = time - MOTION_BUFFER_MS;
  }
  if (!samples.length) {
    playback = time - MOTION_BUFFER_MS;
  } else {
    interval = samples.length === 1 ? gap : .8 * interval + .2 * gap;
  }
  const previousMode = trains.find(t => t.id === selected)?.mode;
  lastArrival = now;
  trains = Array.isArray(batch) ? batch : [];
  if (selected && previousMode !== trains.find(t => t.id === selected)?.mode) void Promise.all([loadBranches(), loadRoutePlan()]);
  samples.push({time, rows:new Map(trains.map(t => [t.id, t]))});
  while (samples.length > MOTION_HISTORY) samples.shift();
  for (const [id, state] of motionByTrain) {
    if (!samples.at(-1).rows.has(id)) state.missingSince ||= now;
  }
  if (!animation) lastDraw = now;
  ensureAnimation();
}
const background = document.createElement('canvas');
let cached = null;
function draw(now = performance.now()) {
  advance(now);
  const target = following && trains.find(t => t.id === selected);
  if (target) {
    const center = displayed(target), followDelta = followDraw ? Math.max(0, Math.min(100, now - followDraw)) : 100;
    const followAmount = 1 - Math.exp(-followDelta / 120);
    view.x += (center.x - view.x) * followAmount;
    view.z += (center.z - view.z) * followAmount;
  }
  followDraw = now;
  ctx.clearRect(0, 0, width, height);
  if (!width || !height) return;
  const pad = 96, ratio = canvas.width / width;
  const key = [width,height,ratio,view.scale,element('show-area').checked,element('show-track').checked,element('destination').value].join(':');
  if (!cached || cached.key !== key || cached.tracks !== tracks || Math.abs(screenX(cached.x)-width/2) > pad-2 || Math.abs(screenY(cached.z)-height/2) > pad-2) {
    cached = {key,tracks,x:view.x,z:view.z};
    const w = Math.ceil((width+2*pad)*ratio), h = Math.ceil((height+2*pad)*ratio);
    if (background.width !== w || background.height !== h) { background.width = w; background.height = h; }
    const layer = background.getContext('2d');
    layer.setTransform(ratio,0,0,ratio,pad*ratio,pad*ratio);
    layer.clearRect(-pad,-pad,w/ratio,h/ratio);
    drawBase(layer,pad);
  }
  ctx.drawImage(background,screenX(cached.x)-width/2-pad,screenY(cached.z)-height/2-pad,background.width/ratio,background.height/ratio);
  drawSections();
  drawTrains();
}
function drawBase(ctx,pad) {
  const stride = 2 ** Math.round(Math.log2(56 / view.scale)) * view.scale;
  ctx.strokeStyle = '#292929';
  ctx.lineWidth = 1;
  ctx.beginPath();
  for (let x = (screenX(0)+pad) % stride - pad; x < width+pad; x += stride) { ctx.moveTo(x, -pad); ctx.lineTo(x, height+pad); }
  for (let y = (screenY(0)+pad) % stride - pad; y < height+pad; y += stride) { ctx.moveTo(-pad, y); ctx.lineTo(width+pad, y); }
  ctx.stroke();
  ctx.beginPath();
  if (element('show-area').checked) for (const row of [...stations,...depots]) {
    const x=screenX(row.x1), z=screenY(row.z1), w=(row.x2-row.x1)*view.scale, h=(row.z2-row.z1)*view.scale;
    const color = `#${(row.color & 0xffffff).toString(16).padStart(6,'0')}`;
    ctx.fillStyle=color+'18'; ctx.strokeStyle=color+'aa'; ctx.fillRect(x,z,w,h); ctx.strokeRect(x,z,w,h);
  }
  if (element('show-track').checked) for (const track of tracks) track.points.forEach(([x, z], i) => {
    if (i === 0) ctx.moveTo(screenX(x), screenY(z));
    else ctx.lineTo(screenX(x), screenY(z));
  });
  ctx.lineWidth = 1;
  ctx.strokeStyle = '#7594a4';
  ctx.stroke();
  for (const station of platforms) {
    const x = screenX(station.x), y = screenY(station.z);
    ctx.fillStyle = '#bba2ff';
    ctx.fillRect(x - 2, y - 2, 4, 4);
    if (view.scale > 1.4 || station.id === element('destination').value) {
      ctx.font = '12px system-ui';
      ctx.fillText(station.name, x + 7, y + 4);
    }
  }
}
const trainLabels = [];
function drawTrains() {
  const phase = performance.now();
  trainLabels.length = 0;
  for (const row of trains) {
    const train = displayed(row);
    const shunting = train.mode === '手动调车';
    const selectedTrain = train.id === selected;
    const accent = shunting ? '#ffb74d' : selectedTrain ? '#fee49a' : train.info?.route ? `#${(train.info.color & 0xffffff).toString(16).padStart(6,'0')}` : '#65e6ed';
    const x = screenX(train.x), y = screenY(train.z);
    if (shunting || selectedTrain) {
      const pulse = (Math.sin(phase / (shunting ? 260 : 420)) + 1) / 2;
      ctx.save();
      ctx.beginPath();
      ctx.arc(x, y, (selectedTrain ? 10 : 8) + pulse * (selectedTrain ? 4 : 2), 0, 2 * Math.PI);
      ctx.strokeStyle = shunting ? '#ffb74d' : '#fee49a';
      ctx.globalAlpha = .42 + pulse * .38;
      ctx.lineWidth = selectedTrain ? 2.5 : 2;
      if (shunting) { ctx.setLineDash([5, 4]); ctx.lineDashOffset = -phase / 70; }
      ctx.stroke();
      ctx.restore();
    }
    if (view.scale >= .5 && train.cars.length) {
      ctx.save();
      ctx.lineCap = 'round';
      ctx.lineWidth = Math.max(3, Math.min(11, view.scale * 2.6));
      ctx.strokeStyle = accent;
      if (selectedTrain) { ctx.shadowColor = accent; ctx.shadowBlur = 7; }
      for (const car of train.cars) {
        ctx.beginPath();
        ctx.moveTo(screenX(car.x1), screenY(car.z1));
        ctx.lineTo(screenX(car.x2), screenY(car.z2));
        ctx.stroke();
      }
      ctx.restore();
    }
    ctx.save();
    ctx.beginPath();
    ctx.arc(x, y, selectedTrain ? 6.5 : 4, 0, 2 * Math.PI);
    ctx.fillStyle = accent;
    if (selectedTrain) { ctx.shadowColor = accent; ctx.shadowBlur = 10; }
    ctx.fill();
    ctx.restore();
    if (selectedTrain && !element('detail').hidden && !mapDispatching && !canShunt()) {
      const card = element('detail');
      const panel = element('operations-panel');
      const right = width - (panel.hidden ? 6 : panel.offsetWidth + 20) - card.offsetWidth;
      const left = width > 780 ? Math.min(element('catalog').offsetWidth + 20, right) : 4;
      card.style.left = `${Math.max(4,left,Math.min(right,x+10))}px`;
      card.style.top = `${Math.max(4,Math.min(height-card.offsetHeight-6,y+12))}px`;
    }
  }
  // Draw labels after the consists, reserving space for the selected train first.
  ctx.save(); ctx.font = '600 12px system-ui'; ctx.textAlign = 'center';
  const active = trains.find(t => t.id === selected);
  if (active) drawTrainLabel(active);
  for (const train of trains) if (train !== active) drawTrainLabel(train);
  ctx.restore();
}
function drawTrainLabel(train) {
  const number = trainNumber(train);
  if (!number) return;
  const pos = displayed(train), x = screenX(pos.x), y = screenY(pos.z);
  if (x < 0 || x > width || y < 0 || y > height) return;
  const text = train.id === selected || view.scale >= .5 ? `${number} · ${timingText(train)}` : number;
  const w = Math.min(ctx.measureText(text).width + 12, 210);
  const left = Math.max(0, Math.min(width - w, x - w/2)), top = y >= 32 ? y - 31 : y + 10;
  if (trainLabels.some(l => Math.abs(l.top-top) < 21 && left < l.right && left+w > l.left)) return;
  trainLabels.push({train, left, right:left+w, top});
  ctx.fillStyle = '#111518ee'; ctx.fillRect(left,top,w,20);
  ctx.fillStyle = {ontime:'#76dfac', late:'#ff928b', early:'#8dcffd', unknown:'#d1d9dc'}[timing(train)];
  ctx.fillText(text,left+w/2,top+14,w-10);
}

function fit() {
  let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
  for (const track of tracks) for (const [x, z] of track.points) {
    left = Math.min(left, x); right = Math.max(right, x);
    top = Math.min(top, z); bottom = Math.max(bottom, z);
  }
  if (Number.isFinite(left)) view = {x: (left + right) / 2, z: (top + bottom) / 2,
    scale: Math.max(.00001, Math.min(8, (width - 60) / Math.max(1, right - left), (height - 60) / Math.max(1, bottom - top)))};
  draw();
}

let expanded = false, following = false, live = false, frame = 0;
const previewSize = 5;
const search = element('train-search');
function replayDetailAnimation() {
  const card = element('detail');
  card.classList.remove('detail-refresh');
  void card.offsetWidth;
  card.classList.add('detail-refresh');
  setTimeout(() => card.classList.remove('detail-refresh'), 220);
}
function selectTrain(id, center = false) {
  if (selected !== id) element('detail').scrollTop = 0;
  selected = id;
  endSelection();
  following = false;
  const train = trains.find(row => row.id === id);
  if (center && train) {
    view.x = train.x; view.z = train.z;
    if (width <= 780 && !element('operations-panel').hidden) element('operations').click();
  }
  trainList(); draw();
  if (train) replayDetailAnimation();
  void Promise.all([loadBranches(), loadRoutePlan()]);
}
function trainState(t) {
  if (t.onRoute === false) return '车厂待命';
  if (t.mode !== '时刻表') return t.mode;
  if (t.duty?.stops?.length && t.duty.nextStopIndex === t.duty.stops.length) return '回库中';
  if (t.info?.doors) return '停站开门';
  return t.speed > 0.1 ? '运行中' : '停车';
}
function dutyStop(t) { return t.duty?.stops?.[t.duty.nextStopIndex]; }
function trainNumber(t) { return t.currentTrainNumber || dutyStop(t)?.number || ''; }
function trainLabel(t) { return [trainNumber(t), t.id].filter(Boolean).join(' · '); }
function trainRoute(t) { return t.info?.route || t.routeName || dutyStop(t)?.route || ''; }
function focusDutyStop() {
  const scroll = element('duty-scroll');
  const row = scroll.querySelector('[aria-current]') || element('duty-stops').lastElementChild;
  if (row && element('car-duty').open) scroll.scrollTop = row.offsetTop - (scroll.clientHeight - row.offsetHeight)/2;
}
element('car-duty').ontoggle = focusDutyStop;
let renderedDuty = '';
function renderDuty(train) {
  const panel = element('car-duty'), duty = train?.duty;
  panel.hidden = !Array.isArray(duty?.stops) || !duty.stops.length;
  if (panel.hidden) { renderedDuty = ''; return; }
  const {stops, nextStopIndex:index} = duty;
  const next = stops[index], state = train.info?.doors ? '停靠' : '下一站';
  const progress = next ? `${state} ${next.station || next.platform}（${index+1}/${stops.length}）` : `回库中（${stops.length}/${stops.length}）`;
  element('duty-progress').textContent = (live ? '' : '上次更新 · ') + progress;
  // SSE snapshots arrive twice a second. Keep the table and its scroll position between changes.
  const key = JSON.stringify([train.id, duty]);
  if (key === renderedDuty) return;
  renderedDuty = key;
  element('duty-meta').textContent = `计划发车 ${duty.departure || '—'} · 运营时区（+1 为次日）`;
  const body = element('duty-stops'); body.replaceChildren();
  stops.forEach((stop, i) => {
    const row = body.insertRow();
    if (i < index) row.className = 'passed';
    if (i === index) row.setAttribute('aria-current', 'step');
    const name = document.createElement('th'), service = document.createElement('small');
    name.scope = 'row';
    name.textContent = `${i === index ? '▶ ' : ''}${[stop.station,stop.platform].filter(Boolean).join(' · ') || '—'}`;
    const number = stop.departureNumber ? `${stop.number} → ${stop.departureNumber}` : stop.number;
    service.textContent = [number,stop.route].filter(Boolean).join(' · ');
    name.append(service); row.append(name);
    row.insertCell().textContent = stop.arrival || '—';
    row.insertCell().textContent = stop.departure || '—';
  });
  focusDutyStop();
}
const timingLabels = {ontime:'正点', late:'晚点', early:'早到', unknown:'无数据'};
let timingFilter = '';
function timing(t) {
  if (!live || !Number.isFinite(t.deviationMs)) return 'unknown';
  return t.deviationMs > 30000 ? 'late' : t.deviationMs < -30000 ? 'early' : 'ontime';
}
function timingText(t) {
  if (!live) return '未连接';
  const kind = timing(t);
  if (kind === 'unknown') return timingLabels[kind];
  const seconds = Math.round(Math.abs(t.deviationMs) / 1000);
  if (!seconds) return '正点';
  const duration = `${Math.floor(seconds / 60)}分${String(seconds % 60).padStart(2,'0')}秒`;
  return kind === 'ontime' ? `正点（${t.deviationMs > 0 ? '晚' : '早'}${seconds}秒）` : `${timingLabels[kind]} ${duration}`;
}
const timingButtons = element('punctuality').querySelectorAll('button');
for (const button of timingButtons) button.onclick = () => {
  timingFilter = timingFilter === button.dataset.timing ? '' : button.dataset.timing;
  if (element('operations-panel').hidden) element('operations').click();
  expanded = false; trainList();
};
function trainList() {
  element('status').setAttribute('aria-busy', String(sending));
  const counts = {ontime:0, late:0, early:0, unknown:0};
  for (const t of trains) counts[timing(t)]++;
  for (const button of timingButtons) {
    const kind = button.dataset.timing;
    button.textContent = `${timingLabels[kind]} ${live ? counts[kind] : '—'}`;
    button.setAttribute('aria-pressed', String(timingFilter === kind));
    button.disabled = !live;
  }
  const query = search.value.trim().toLocaleLowerCase();
  const matches = trains.filter(t => (!live || !timingFilter || timing(t) === timingFilter) && (!query ||
    [t.id, trainNumber(t), t.info?.number, trainRoute(t), t.next, t.nextStation, dutyStop(t)?.station, t.info?.depot, t.info?.origin,
      t.info?.direction, t.destination, trainState(t), timingLabels[timing(t)]].some(v => v && String(v).toLocaleLowerCase().includes(query))));
  const rows = expanded ? matches : matches.slice(0, previewSize);
  const list = element('trains');
  const focused = document.activeElement?.dataset.train;
  list.replaceChildren();
  for (const t of rows) {
    const button = document.createElement('button');
    button.type = 'button'; button.dataset.train = t.id;
    if (trainNumber(t)) {
      const number = document.createElement('strong'); number.textContent = trainNumber(t); button.append(number, ' · ');
    }
    button.append(`${trainRoute(t) || '列车'} · ${t.id} · ${trainState(t)}${t.mode === '手动调车' ? ' · 调车中' : ''} · ${Math.round(t.speed)} km/h`);
    const badge = document.createElement('span');
    badge.dataset.timing = timing(t); badge.textContent = timingText(t); button.append(badge);
    if (t.mode === '手动调车') button.classList.add('shunting');
    button.setAttribute('aria-pressed', String(selected === t.id));
    list.append(button);
    if (focused === t.id) button.focus({preventScroll:true});
  }
  if (!matches.length) list.textContent = query || timingFilter ? '没有匹配的列车' : '暂无在途列车';
  element('count').textContent = `${rows.length} / ${matches.length}`;
  element('expand').hidden = matches.length <= previewSize;
  element('expand').textContent = expanded ? '收起' : `展开全部 ${matches.length} 列`;
  element('expand').setAttribute('aria-expanded', String(expanded));
  const t = trains.find(row => row.id === selected);
  if (!t || !live || sending || (mapDispatching && !t.onRoute)) endSelection();
  if (!t) { selected = ''; following = false; }
  element('detail').hidden = !t;
  element('detail').classList.toggle('picking', Boolean(mapDispatching || canShunt()));
  renderDuty(t);
  if (t) {
    const info = t.info || {};
    element('car-title').textContent = trainNumber(t) ? `车次 ${trainNumber(t)}` : info.number || `列车 ${t.id}`;
    element('car-state').textContent = `${trainState(t)}${t.mode === '手动调车' ? ' · 网页调车中' : ''} · ${t.cars.length} 节 · ${Math.round(t.speed)} km/h`;
    const fields = [['当前车次',trainNumber(t)],['下一站',t.next || t.nextStation || (!info.doors && dutyStop(t)?.station)],['运行方向',info.direction],['线路',[trainRoute(t),info.number].filter(Boolean).join(' · ')],['始发站',info.origin],['车厂',info.depot],['编号',t.id],['目标距离',t.meters >= 0 ? `${Math.round(t.meters)} m` : ''],['调度目标',t.destination],['最近操作',info.operator]];
    fields.unshift(['正晚点', timingText(t)], ['加速度', `${Number(t.acceleration || 0).toFixed(3)} m/s²`], ['制动减速度', `${Number(t.braking || 0).toFixed(3)} m/s²`]);
    const dl = element('car-fields'); dl.replaceChildren();
    for (const [key,value] of fields) {
      const dt = document.createElement('dt'), dd = document.createElement('dd');
      if (key === '正晚点') dd.dataset.timing = timing(t);
      dt.textContent = key; dd.textContent = value || '—'; dl.append(dt,dd);
    }
    element('follow').textContent = following ? '停止跟踪' : '跟踪列车';
    element('quick').textContent = t.mode === '紧急停车' ? '恢复运行' : '紧急停车';
    element('quick-hold').textContent = t.mode === '扣车' ? '解除扣车' : '扣车';
    element('delete-train').hidden = !admin;
    element('fleet-controls').hidden = !admin;
    element('online-train').disabled = sending || !live || t.onRoute;
    element('offline-train').disabled = sending || !live || !t.onRoute;
    element('map-dispatch').disabled = sending || !live || !t.onRoute;
    element('shunt-controls').hidden = !admin;
    element('shunt-state').textContent = t.mode === '手动调车' ? '正在网页调车，请选择前方进路或换向' : '可将已停车列车接入网页调车';
    element('shunt-enter').disabled = sending || !live || t.mode === '手动调车' || t.speed > 0.1;
    element('shunt-reverse').disabled = sending || !live || t.mode !== '手动调车' || t.speed > 0.1;
    renderBranches();
    if (following) { view.x = t.x; view.z = t.z; }
  }
  element('selected').textContent = t ? trainLabel(t) : '请选择列车';
  const disabled = sending || !t || !live;
  element('send').disabled = disabled || !element('destination').value;
  for (const button of document.querySelectorAll('[data-action], #quick, #quick-hold')) button.disabled = disabled;
  element('delete-train').hidden = !admin || !t;
  if (!t) { element('shunt-controls').hidden = true; shuntBranches = []; shuntPlan = null; }
  renderRoutePlan();
}
function renderBranches() {
  const list = element('shunt-branches');
  list.replaceChildren();
  const train = trains.find(row => row.id === selected);
  if (!train || train.mode !== '手动调车') return;
  if (!shuntBranches.length) { list.textContent = loadingBranches ? '正在读取前方进路…' : '前方暂无可选进路'; return; }
  for (const branch of shuntBranches) {
    const button = document.createElement('button');
    button.type = 'button'; button.dataset.branch = String(branch.index);
    const aspect = branch.signal === 2 ? '红灯' : branch.signal === 1 ? '黄灯' : '绿灯';
    button.textContent = `进路 ${branch.index} · ${Math.round(branch.remaining)} m · ${Math.round(branch.angle)}° · ${aspect}`;
    button.className = branch.signal === 2 ? 'red' : branch.signal === 1 ? 'yellow' : 'green';
    button.disabled = sending || loadingBranches;
    list.append(button);
  }
}
function renderRoutePlan() {
  const panel = element('shunt-plan');
  const train = trains.find(row => row.id === selected);
  const active = admin && live && train?.mode === '手动调车';
  panel.hidden = !active;
  if (!active) return;
  const plan = shuntPlan;
  element('shunt-plan-state').textContent = loadingPlan ? '正在读取预选进路…' : plan?.committed ? '已确认 · 车辆将按计划接续' : plan ? '草稿 · 选择下一组道岔后加入计划' : '等待读取进路计划';
  const steps = element('shunt-plan-steps'); steps.replaceChildren();
  for (const [index, step] of (plan?.steps || []).entries()) {
    const item = document.createElement('li');
    item.textContent = `${step.angle === 0 ? '直线' : step.angle < 0 ? '左切' : '右切'} → ${step.destination} · ${step.kmh} km/h`;
    steps.append(item);
  }
  element('shunt-plan-destination').value = plan?.destination || '';
  const choices = element('shunt-plan-choices'); choices.replaceChildren();
  for (const branch of plan?.choices || []) {
    const button = document.createElement('button');
    button.type = 'button'; button.dataset.planBranch = String(branch.index);
    const aspect = branch.signal === 2 ? '红灯' : branch.signal === 1 ? '黄灯' : '绿灯';
    button.textContent = `加入 ${branch.index} · ${Math.round(branch.remaining)} m · ${Math.round(branch.angle)}° · ${aspect}`;
    button.className = branch.signal === 2 ? 'red' : branch.signal === 1 ? 'yellow' : 'green';
    button.disabled = sending || loadingPlan;
    choices.append(button);
  }
  if (!plan?.choices?.length) choices.textContent = loadingPlan ? '正在读取下一组道岔…' : '暂无可预选道岔';
  for (const id of ['shunt-plan-set-destination','shunt-plan-undo','shunt-plan-clear','shunt-plan-confirm']) {
    const button = element(id); button.disabled = sending || loadingPlan || !plan;
  }
  element('shunt-plan-undo').disabled = sending || loadingPlan || !plan?.steps?.length;
  element('shunt-plan-clear').disabled = sending || loadingPlan || !plan || (!plan.steps?.length && !plan.destination);
  element('shunt-plan-confirm').disabled = sending || loadingPlan || !plan?.steps?.length || Boolean(plan.committed);
}
async function loadRoutePlan() {
  const version = ++planVersion;
  const train = trains.find(row => row.id === selected);
  shuntPlan = null;
  loadingPlan = admin && train?.mode === '手动调车';
  renderRoutePlan();
  if (!loadingPlan) return;
  try {
    const plan = await request('shunt', {dimension: element('dimension').value, train: selected, action: 'plan'});
    if (version === planVersion && selected === train.id) shuntPlan = plan;
  } catch (error) {
    if (version === planVersion && selected === train.id) status(error.message, true);
  } finally {
    if (version === planVersion) { loadingPlan = false; trainList(); draw(); }
  }
}
async function loadBranches() {
  const version = ++branchVersion;
  const train = trains.find(row => row.id === selected);
  shuntBranches = [];
  loadingBranches = admin && train?.mode === '手动调车';
  clearHover(); renderBranches();
  if (!loadingBranches) return;
  try {
    const branches = await request('shunt', {dimension: element('dimension').value, train: selected, action: 'branches'});
    if (version === branchVersion && selected === train.id) shuntBranches = branches;
  } catch (error) {
    if (version === branchVersion && selected === train.id) status(error.message, true);
  } finally {
    if (version === branchVersion) { loadingBranches = false; trainList(); draw(); }
  }
}
function setLive(value, message) {
  live = value; element('live').textContent = message; trainList();
  if (!element('timetable-panel').hidden) drawTimetable();
  if (!animation) draw();
}
search.addEventListener('input', () => { expanded = false; trainList(); });
element('expand').onclick = () => { expanded = !expanded; trainList(); };
element('trains').onclick = e => { const id = e.target.closest('button')?.dataset.train; if (id) selectTrain(id, true); };
element('follow').onclick = () => { following = !following; trainList(); draw(); };
element('dismiss').onclick = () => selectTrain('');
element('delete-train').onclick = async () => {
  const train = trains.find(row => row.id === selected);
  if (!train || !confirm(`确认删除列车 ${trainLabel(train)}？此操作不可恢复。`)) return;
  try { sending = true; trainList(); const response = await request('dispatch', {dimension: element('dimension').value, train: train.id, action: 'delete'}); trains = trains.filter(row => row.id !== train.id); selected = ''; shuntBranches = []; trainList(); draw(); status(response.message); }
  catch (error) { status(error.message, true); }
  finally { sending = false; trainList(); }
};
element('online-train').onclick = () => sendDispatch({action: 'online'});
element('offline-train').onclick = () => {
  const train = trains.find(row => row.id === selected);
  if (train && confirm(`确认将列车 ${trainLabel(train)} 下线并回库？`)) sendDispatch({action: 'offline'});
};
element('map-dispatch').onclick = () => {
  if (!selected) return;
  if (mapDispatching) { endSelection(); status('已取消地图派车'); draw(); return; }
  clearHover(); following = false; mapDispatching = true;
  element('show-track').checked = true;
  element('map-dispatch').textContent = '取消派车';
  status('靠近轨道选择区间，点击确认派车 · Esc 取消');
  trainList();
  draw();
};
element('shunt-enter').onclick = async () => { await shuntRequest({action: 'enter'}); };
element('shunt-reverse').onclick = async () => { await shuntRequest({action: 'reverse'}); };
element('shunt-branches').onclick = async event => {
  const index = event.target.dataset.branch;
  const branch = shuntBranches.find(row => String(row.index) === index);
  if (branch) await shuntRequest({action: 'choose', number: branch.index, section: branch.section});
};
element('shunt-plan-choices').onclick = async event => {
  const index = event.target.dataset.planBranch;
  const branch = shuntPlan?.choices?.find(row => String(row.index) === index);
  if (branch) await shuntRequest({action: 'plan-add', number: branch.index, section: branch.destination});
};
element('shunt-plan-set-destination').onclick = async () => {
  await shuntRequest({action: 'plan-destination', section: element('shunt-plan-destination').value});
};
element('shunt-plan-undo').onclick = async () => { await shuntRequest({action: 'plan-undo'}); };
element('shunt-plan-clear').onclick = async () => { await shuntRequest({action: 'plan-clear'}); };
element('shunt-plan-confirm').onclick = async () => { await shuntRequest({action: 'plan-confirm'}); };
async function shuntRequest(fields) {
  if (!selected || sending || !live) return;
  sending = true; trainList();
  try { const response = await request('shunt', {dimension: element('dimension').value, train: selected, ...fields}); status(response.message || '进路计划已更新'); await Promise.all([loadBranches(), loadRoutePlan()]); }
  catch (error) { status(error.message, true); }
  finally { sending = false; trainList(); }
}
element('quick').onclick = () => sendDispatch({action: trains.find(t => t.id === selected)?.mode === '紧急停车' ? 'resume' : 'emergency'});
element('quick-hold').onclick = () => sendDispatch({action: trains.find(t => t.id === selected)?.mode === '扣车' ? 'release' : 'hold'});
function hitTrain(x, y) {
  const label = trainLabels.find(l => x >= l.left && x <= l.right && y >= l.top && y <= l.top+20);
  if (label) return label.train;
  let best, nearest = 12;
  for (const row of trains) {
    const train = displayed(row);
    let distance = Math.hypot(x-screenX(train.x), y-screenY(train.z));
    if (view.scale >= .5) for (const car of train.cars) {
      const ax = screenX(car.x1), ay = screenY(car.z1), dx = screenX(car.x2)-ax, dy = screenY(car.z2)-ay;
      const ratio = Math.max(0, Math.min(1, ((x-ax)*dx+(y-ay)*dy)/(dx*dx+dy*dy || 1)));
      distance = Math.min(distance, Math.hypot(x-ax-ratio*dx,y-ay-ratio*dy));
    }
    if (distance < nearest) { nearest = distance; best = train; }
  }
  return best;
}
function clearHover() {
  if (!hover) return;
  clearTimeout(hover.timer);
  hover = null;
  canvas.style.cursor = '';
}
function endSelection() {
  clearHover(); mapDispatching = false;
  element('detail').classList.remove('picking');
  element('map-dispatch').textContent = '地图派车';
}
function canShunt() {
  return admin && live && !sending && !mapDispatching && shuntBranches.length &&
    trains.some(t => t.id === selected && t.mode === '手动调车');
}
function indexTracks() {
  trackById.clear();
  for (const track of tracks) {
    if (!track.id) continue;
    trackById.set(track.id, track);
    const distances = [0];
    let left = Infinity, right = -Infinity, top = Infinity, bottom = -Infinity;
    track.points.forEach(([x,z], i) => {
      left = Math.min(left,x); right = Math.max(right,x); top = Math.min(top,z); bottom = Math.max(bottom,z);
      if (i) distances.push(distances[i-1] + Math.hypot(x-track.points[i-1][0],z-track.points[i-1][1]));
    });
    track.bounds = {left,right,top,bottom}; track.distances = distances;
  }
}
function nearestSection(x,y) {
  let best = null, distance = 14;
  const candidates = mapDispatching ? trackById.values() : shuntBranches.map(b => trackById.get(b.section)).filter(Boolean);
  for (const track of candidates) {
    const {left,right,top,bottom} = track.bounds;
    if (x < screenX(left)-distance || x > screenX(right)+distance || y < screenY(top)-distance || y > screenY(bottom)+distance) continue;
    for (let i = 1; i < track.points.length; i++) {
      const a = track.points[i-1], b = track.points[i];
      const ax = screenX(a[0]), ay = screenY(a[1]), dx = screenX(b[0])-ax, dy = screenY(b[1])-ay;
      const ratio = Math.max(0,Math.min(1,((x-ax)*dx+(y-ay)*dy)/(dx*dx+dy*dy || 1)));
      const hit = Math.hypot(x-ax-dx*ratio,y-ay-dy*ratio);
      if (hit < distance) { distance = hit; best = track; }
    }
  }
  return best;
}
function strokeSection(track, color, size, from = 0, to = 1) {
  if (!track) return;
  const {points, distances} = track, total = distances.at(-1);
  const start = Math.min(from,to)*total, end = Math.max(from,to)*total;
  ctx.beginPath(); ctx.strokeStyle = color; ctx.lineWidth = size;
  for (let i = 1; i < points.length; i++) {
    const a = distances[i-1], b = distances[i];
    if (b <= start || a >= end || b <= a) continue;
    const [x,z] = points[i-1], dx = points[i][0]-x, dz = points[i][1]-z;
    const lo = Math.max(0,(start-a)/(b-a)), hi = Math.min(1,(end-a)/(b-a));
    ctx.moveTo(screenX(x+lo*dx),screenY(z+lo*dz)); ctx.lineTo(screenX(x+hi*dx),screenY(z+hi*dz));
  }
  ctx.stroke();
}
function drawSections() {
  if (!element('show-track').checked || (!mapDispatching && !canShunt())) return;
  const phase = performance.now();
  ctx.save();
  ctx.lineCap = 'round';
  if (canShunt()) for (const branch of shuntBranches) {
    const color = branch.signal === 2 ? '#ee6565' : branch.signal === 1 ? '#e7c35c' : '#62d993';
    strokeSection(trackById.get(branch.section), `${color}66`, 11);
    strokeSection(trackById.get(branch.section), color, 4);
  }
  if (hover) {
    strokeSection(hover.track, hover.error ? '#ff6565' : '#ffbb45', 12);
    ctx.save();
    ctx.setLineDash([12, 8]);
    ctx.lineDashOffset = -phase / 55;
    for (const part of hover.preview?.sections || []) {
      const track = trackById.get(part.id);
      strokeSection(track, '#24f5dc66', 12, part.from, part.to);
      strokeSection(track, '#24f5dc', 5, part.from, part.to);
    }
    ctx.restore();
  }
  ctx.restore();
}

function showSection(track) {
  if ((hover?.track ?? null) === track) return;
  clearHover();
  if (!track) { status(mapDispatching ? '靠近轨道选择区间 · Esc 取消' : '请选择前方进路'); draw(); return; }
  const branch = mapDispatching ? null : shuntBranches.find(b => b.section === track.id);
  const item = hover = {track, branch, preview: branch?.preview};
  canvas.style.cursor = 'pointer';
  if (branch) describeSection(item);
  else {
    status('正在计算停车区间…');
    item.timer = setTimeout(() => previewSection(item), 110);
  }
  draw();
}
function describeSection(item) {
  const preview = item.preview;
  item.label = `${item.branch ? '进路 '+item.branch.index+' 通过时' : '区间末端停车'} · 车长 ${preview.length.toFixed(1)} m · 占用 ${new Set(preview.sections.map(s => s.id)).size} 段`;
  status(item.label);
}
async function previewSection(item) {
  try {
    const preview = await request('dispatch', {dimension: element('dimension').value, train: selected, action:'preview-section', section:item.track.id});
    if (hover !== item) return;
    item.preview = preview; describeSection(item);
  } catch (error) {
    if (hover !== item) return;
    item.error = true; status(error.message,true);
  }
  draw();
  if (item.clicked && !item.error) confirmSection(item);
}
function confirmSection(item) {
  if (!item.preview) { item.clicked = true; return; }
  item.clicked = false;
  const train = trains.find(t => t.id === selected);
  if (!train || !confirm(`列车 ${trainLabel(train)} · ${item.label}，确认${item.branch ? '选择进路' : '派车'}？`)) return;
  endSelection(); draw();
  if (item.branch) shuntRequest({action:'choose', number:item.branch.index, section:item.track.id});
  else sendDispatch({action:'manual-dispatch', section:item.track.id});
}
window.addEventListener('keydown', event => {
  if (event.key === 'Escape' && (mapDispatching || hover)) { endSelection(); status('已取消选择'); draw(); }
});
canvas.addEventListener('pointerleave', () => { if (hover) showSection(null); });

async function refreshMap(resetView) {
  const world = element('dimension').value;
  if (!world) return;
  const version = ++revision, initialFrame = frame;
  try {
    status('读取轨道…');
    const snapshot = await request('map', {dimension: world});
    if (version !== revision) return;
    clearHover(); tracks = snapshot.tracks; indexTracks(); if (frame === initialFrame) trains = snapshot.trains; platforms = snapshot.platforms;
    platformById.clear();
    for (const platform of platforms) platformById.set(platform.id, platform);
    const destination = element('destination');
    const previous = destination.value;
    destination.replaceChildren(new Option('选择站台', ''));
    for (const platform of platforms) destination.add(new Option(`${platform.name} · ${platform.id}`, platform.id));
    if (platformById.has(previous)) destination.value = previous;
    stations = snapshot.stations || []; depots = snapshot.depots || [];
    setRoutes(snapshot.routes); catalog();
    syncPlanDepots();
    if (planEl('timetable-settings').open && !planState.snapshot) void loadPlan();
    trainList();
    if (resetView) fit(); else draw();
    status(`${tracks.length} 段轨道 · ${trains.length} 列车`);
  } catch (error) { if (version === revision) status(error.message, true); }
}

canvas.addEventListener('pointerdown', event => {
  if (event.button !== 0) return;
  drag = {id: event.pointerId, x: event.offsetX, y: event.offsetY, view: {...view}};
  canvas.setPointerCapture(event.pointerId);
});
canvas.addEventListener('pointermove', event => {
  if (!drag) {
    if (element('show-track').checked && (mapDispatching || canShunt())) showSection(nearestSection(event.offsetX,event.offsetY));
    return;
  }
  if (drag.id !== event.pointerId || Math.hypot(event.offsetX-drag.x,event.offsetY-drag.y) < 4) return;
  drag.moved = true; clearHover(); following = false;
  view.x = drag.view.x - (event.offsetX - drag.x) / view.scale;
  view.z = drag.view.z - (event.offsetY - drag.y) / view.scale;
  draw();
});
canvas.addEventListener('pointerup', event => {
  if (drag?.id !== event.pointerId) return;
  if (!drag.moved && Math.hypot(event.offsetX - drag.x, event.offsetY - drag.y) < 4) {
    if (element('show-track').checked && (mapDispatching || canShunt())) {
      const track = nearestSection(event.offsetX,event.offsetY);
      if (track) {
        drag = null; showSection(track); confirmSection(hover); return;
      }
      if (mapDispatching) { status('请靠近目标轨道区间',true); drag = null; return; }
    }
    const match = hitTrain(event.offsetX, event.offsetY);
    if (match) selectTrain(match.id);
  }
  drag = null;
});
canvas.addEventListener('pointercancel', () => { drag = null; });
canvas.addEventListener('wheel', event => {
  event.preventDefault();
  const scale = Math.min(24, Math.max(.00001, view.scale * Math.exp(-event.deltaY * .0015)));
  view.x += (event.offsetX - width / 2) * (1 / view.scale - 1 / scale);
  view.z += (event.offsetY - height / 2) * (1 / view.scale - 1 / scale);
  view.scale = scale;
  if (element('show-track').checked && (mapDispatching || canShunt())) showSection(nearestSection(event.offsetX,event.offsetY));
  draw();
}, {passive: false});

element('destination').addEventListener('change', () => { trainList(); draw(); });
element('fit').addEventListener('click', fit);
element('refresh').addEventListener('click', () => element('dimension').value ? refreshMap(false) : loadDimensions());
element('dimension').addEventListener('change', () => {
  revision++; selected = ''; following = false; trains = []; tracks = []; trackById.clear(); platforms = [];
  void Promise.all([loadBranches(), loadRoutePlan()]);
  platformById.clear(); stations = []; depots = []; setRoutes([]); catalog();
  element('destination').replaceChildren(new Option('选择站台', ''));
  expanded = false; search.value = ''; trainList(); draw(); connectTrains(); refreshMap(true);
  if (element('lift-settings').open) loadLifts();
  if (element('timetable-settings').open) syncPlanDepots();
});
element('show-track').onchange = () => { endSelection(); draw(); };
async function sendDispatch(fields) {
  if (!selected || sending || !live) return;
  sending = true; trainList();
  try {
    const response = await request('dispatch', {dimension: element('dimension').value, train: selected, ...fields});
    status(response.message);
  } catch (error) { status(error.message, true); }
  finally { sending = false; trainList(); }
}
element('dispatch').addEventListener('submit', event => {
  event.preventDefault();
  sendDispatch({platform: element('destination').value});
});
for (const button of document.querySelectorAll('[data-action]')) {
  button.addEventListener('click', () => sendDispatch({action: button.dataset.action}));
}
let closeLiveConnection;
function connectTrains() {
  closeLiveConnection?.();
  resetMotion();
  const dimension = element('dimension').value;
  if (!dimension) return;
  let active = true, lastPush = 0, pushVersion = 0, polling = false;
  setLive(false, '正在连接…');
  const stream = typeof EventSource === 'function' ? new EventSource(`/api/trains/stream?dimension=${encodeURIComponent(dimension)}`) : null;
  function receive(batch, message) {
    if (!Array.isArray(batch?.trains)) throw new Error('列车数据暂不可用');
    frame++; updatePositions(batch.trains, batch.sampledAt); setLive(true, message);
  }
  async function poll() {
    if (!active || polling || Date.now()-lastPush < 3500) return;
    polling = true;
    const version = pushVersion;
    try {
      const response = await request('trains', {dimension});
      if (active && version === pushVersion) receive(response, '实时更新（轮询）');
    } catch { if (active && version === pushVersion) setLive(false, '列车连接中断，正在重试…'); }
    finally { polling = false; }
  }
  if (stream) {
    stream.onmessage = e => {
      if (!active) return;
      try { receive(JSON.parse(e.data), '实时连接中'); lastPush = Date.now(); pushVersion++; }
      catch { lastPush = 0; void poll(); }
    };
    stream.addEventListener('expired', () => { if (active) location.replace('/login'); });
    const interrupted = () => { if (active) { lastPush = 0; setLive(false,'正在重新连接…'); void poll(); } };
    stream.addEventListener('offline',interrupted); stream.onerror = interrupted;
  }
  const timer = setInterval(poll,1500);
  closeLiveConnection = () => { active = false; clearInterval(timer); stream?.close(); };
}
new ResizeObserver(resize).observe(canvas);
let loadingDimensions = false;
async function loadDimensions() {
  if (loadingDimensions || !element('identity').textContent) return;
  loadingDimensions = true;
  try {
    const dimensions = await request('dimensions');
    element('dimension').replaceChildren(...dimensions.map(dimension => new Option(dimension, dimension)));
    if (!dimensions.length) { status('暂无运行中的 MTR 世界', true); return; }
    await refreshMap(true);
    connectTrains();
  } catch (error) { status(error.message, true); }
  finally { loadingDimensions = false; }
}
request('session').then(account => {
  admin = account.role === 'admin';
  const planSettings = element('timetable-settings');
  if (planSettings) planSettings.hidden = false;

  element('identity').textContent = `${account.username} · ${admin ? '管理员' : '只读'}`;
  for (const id of ['quick-controls', 'accounts-link', 'dispatch', 'route-editor', 'tuning-settings', 'stop-settings', 'lift-settings', 'shunt-controls']) element(id).hidden = !admin;
  loadDimensions();
}).catch(error => status(error.message, true));
element('logout').addEventListener('click', async () => {
  try { await request('logout', {}); location.replace('/login'); }
  catch (error) { status(error.message, true); }
});

function currentRoute() { return routes.find(route => route.id === element('route').value); }

function setRoutes(input, selectedRoute = element('route').value) {
  routes = input;
  const routeSelect = element('route');
  routeSelect.replaceChildren(new Option('新建线路', ''));
  for (const route of routes) routeSelect.add(new Option(`${route.name} · ${route.id}`, route.id));
  if (routes.some(route => route.id === selectedRoute)) routeSelect.value = selectedRoute;
  const options = platforms.map(platform => new Option(platform.name, platform.id));
  element('route-platform').replaceChildren(...options);
  resetRouteOrder();
  syncTimetableRoutes();
}
function resetRouteOrder() {
  const route = currentRoute();
  element('route-name').value = route?.name || '';
  stopOrder = route?.stops.slice() || [];
  element('stop-platform').replaceChildren(...[...new Set(route?.stops.map(stop => stop.platform) || [])]
    .map(id => new Option(platformById.get(id)?.name || id, id)));
  loadStopRule();
  renderRoute();
}

function moveStop(from, to) {
  if (savingRoute || from === to || from < 0 || to < 0 || from >= stopOrder.length || to >= stopOrder.length) return;
  const [stop] = stopOrder.splice(from, 1);
  stopOrder.splice(to, 0, stop);
  renderRoute();
}

function renderRoute() {
  const list = element('route-stops');
  list.replaceChildren();
  element('save-route').disabled = savingRoute || !stopOrder.length || !element('route-name').value.trim();
  element('route').disabled = savingRoute;
  element('route-name').disabled = savingRoute;
  element('add-stop').disabled = savingRoute || !element('route-platform').value || stopOrder.length >= 512;
  stopOrder.forEach((stop, index) => {
    const item = document.createElement('li');
    const label = document.createElement('span');
    label.textContent = platformById.get(stop.platform)?.name || stop.platform;
    item.append(label);
    item.draggable = !savingRoute;
    item.addEventListener('dragstart', event => event.dataTransfer.setData('application/x-lccmtr-stop', String(index)));
    item.addEventListener('dragover', event => event.preventDefault());
    item.addEventListener('drop', event => {
      event.preventDefault();
      const data = event.dataTransfer.getData('application/x-lccmtr-stop');
      if (/^\d+$/.test(data)) moveStop(Number(data), index);
    });
    for (const [difference, text] of [[-1, '上移'], [1, '下移'], [0, '移除']]) {
      const button = document.createElement('button');
      button.type = 'button';
      button.textContent = text;
      button.disabled = savingRoute || index + difference < 0 || index + difference >= stopOrder.length;
      button.addEventListener('click', () => {
        if (difference) moveStop(index, index + difference);
        else { stopOrder.splice(index, 1); renderRoute(); }
      });
      item.append(button);
    }
    list.append(item);
  });
}

element('route').addEventListener('change', resetRouteOrder);
element('route-name').addEventListener('input', renderRoute);
element('add-stop').addEventListener('click', () => {
  stopOrder.push({platform: element('route-platform').value, destination: ''});
  renderRoute();
});
element('route-editor').addEventListener('submit', async event => {
  event.preventDefault();
  if (element('save-route').disabled) return;
  const route = currentRoute();
  const version = revision;
  const name = element('route-name').value;
  savingRoute = true;
  renderRoute();
  try {
    const saved = await request('route', {dimension: element('dimension').value, route: route?.id,
      expected: route?.stops, name, stops: stopOrder});
    if (version !== revision) return;
    setRoutes(routes.filter(item => item.id !== saved.id).concat(saved), saved.id);
    catalog();
    status('已保存线路。请在 MTR 中重新生成相关车厂路径。');
  } catch (error) { status(error.message, true); }
  finally { savingRoute = false; renderRoute(); }
});

let updatingTuning = false;
async function loadTuning(update) {
  if (updatingTuning) return;
  updatingTuning = true;
  const save = element('save-tuning');
  save.disabled = true;
  try {
    const rules = await request('tuning', update);
    element('tuning-early').checked = rules.earlyBraking;
    element('tuning-wait').value = rules.closedWaitMillis;
    save.disabled = false;
    if (update) status('已保存全服运行规则');
  } catch (error) {
    if (update) save.disabled = false;
    status(error.message, true);
  } finally { updatingTuning = false; }
}
element('tuning-settings').addEventListener('toggle', event => { if (event.target.open) loadTuning(); });
element('tuning-editor').addEventListener('submit', event => {
  event.preventDefault();
  loadTuning({earlyBraking: element('tuning-early').checked, closedWaitMillis: element('tuning-wait').valueAsNumber});
});

let ruleVersion = 0;
async function loadStopRule(save = false, rule = null) {
  const version = ++ruleVersion;
  const route = currentRoute()?.id;
  const platform = element('stop-platform').value;
  const buttons = [element('save-stop'), element('reset-stop')];
  buttons.forEach(button => { button.disabled = true; });
  if (!route || !platform || !element('stop-settings').open) return;
  try {
    const data = await request('stop-rule', {dimension: element('dimension').value, route, platform, save, rule});
    if (version !== ruleVersion) return;
    element('stop-closed').checked = data.rule?.keepDoorsClosed || false;
    element('stop-dwell').value = data.rule?.dwellMillis ?? '';
    element('stop-wait').value = data.rule?.closedWaitMillis ?? '';
    buttons.forEach(button => { button.disabled = false; });
    if (save) status('已更新停站规则');
  } catch (error) { if (version === ruleVersion) status(error.message, true); }
}
element('stop-settings').addEventListener('toggle', () => loadStopRule());
element('stop-platform').addEventListener('change', () => loadStopRule());
element('reset-stop').addEventListener('click', () => loadStopRule(true));
element('stop-editor').addEventListener('submit', event => {
  event.preventDefault();
  loadStopRule(true, {keepDoorsClosed: element('stop-closed').checked,
    dwellMillis: element('stop-dwell').valueAsNumber, closedWaitMillis: element('stop-wait').valueAsNumber});
});

function applyLift(profile) {
  element('lift-accel').value = profile.acceleration;
  element('lift-speed').value = profile.speed;
  element('lift-opaque').checked = profile.opaque;
  element('lift-color').value = profile.color;
}
let lifts = [], liftDefaults, liftVersion = 0;
const cabinInputs = [...document.querySelectorAll('[data-cabin]')];
function showLift() {
  const entry = lifts.find(item => item.id === element('lift-id').value);
  element('lift-cabin').hidden = !entry;
  element('lift-cabin').disabled = !entry;
  if (entry) for (const input of cabinInputs) {
    if (input.type === 'checkbox') input.checked = entry.cabin[input.dataset.cabin];
    else input.value = entry.cabin[input.dataset.cabin];
  }
  if (entry || liftDefaults) applyLift(entry?.profile || liftDefaults);
}
async function loadLifts() {
  const version = ++liftVersion;
  const dimension = element('dimension').value;
  const button = element('save-lift');
  button.disabled = true;
  try {
    const [defaults, entries] = await Promise.all([request('lift'), dimension ? request('lifts', {dimension}) : []]);
    if (version !== liftVersion) return;
    liftDefaults = defaults;
    lifts = entries;
    const select = element('lift-id');
    const previous = select.value;
    select.replaceChildren(new Option('全服默认', ''), ...lifts.map(item => new Option(`${item.name || '电梯'} · ${item.id}`, item.id)));
    if (lifts.some(item => item.id === previous)) select.value = previous;
    showLift();
    button.disabled = false;
  } catch (error) { if (version === liftVersion) status(error.message, true); }
}
element('lift-settings').addEventListener('toggle', event => { if (event.target.open) loadLifts(); });
element('lift-id').addEventListener('change', showLift);
element('reset-lift').addEventListener('click', () => saveLift(true));
element('lift-editor').addEventListener('submit', event => { event.preventDefault(); saveLift(false); });
async function saveLift(reset) {
  const button = element('save-lift');
  if (button.disabled) return;
  button.disabled = true;
  const liftId = element('lift-id').value;
  const profile = { acceleration: element('lift-accel').valueAsNumber, speed: element('lift-speed').valueAsNumber,
    opaque: element('lift-opaque').checked, color: element('lift-color').value };
  try {
    if (liftId) {
      const cabin = Object.fromEntries(cabinInputs.map(input => [input.dataset.cabin, input.type === 'checkbox' ? input.checked : input.valueAsNumber]));
      await request('lifts', {dimension: element('dimension').value, liftId, profile, cabin: reset ? null : cabin, reset});
    } else await request('lift', profile);
    await loadLifts();
    status('电梯设置已保存');
  } catch (error) { status(error.message, true); button.disabled = false; }
}

// 区间运行图。运行图使用线路站序绘制，便于在网页中快速查看任意两站之间的运行关系。
const timetableState = { dragging: null, drawn: '' };
const timetableCanvas = element('timetable-canvas');
const timetableCtx = timetableCanvas?.getContext('2d');
function timetableRoute() { return routes.find(route => route.id === element('timetable-route')?.value) || routes[0]; }
function routeStops(route) {
  return (route?.stops || []).map(stop => ({...stop, platform: platformById.get(stop.platform)})).filter(stop => stop.platform);
}
function syncTimetableRoutes() {
  const select = element('timetable-route');
  if (!select) return;
  const previous = select.value;
  select.replaceChildren(...routes.map(route => new Option(`${route.name} · ${route.id}`, route.id)));
  if (routes.some(route => route.id === previous)) select.value = previous;
  if (!select.value && routes[0]) select.value = routes[0].id;
  syncTimetableStops();
}
function syncTimetableStops() {
  const route = timetableRoute(), stops = routeStops(route);
  for (const id of ['timetable-from','timetable-to']) {
    const select = element(id); if (!select) continue;
    const old = Number(select.value);
    select.replaceChildren(...stops.map((stop, index) => new Option(stop.platform.name, index)));
    if (stops.length) select.value = String(Math.min(Number.isInteger(old) ? old : 0, stops.length - 1));
  }
  const from = element('timetable-from'), to = element('timetable-to');
  if (from && to && Number(to.value) <= Number(from.value)) to.value = String(Math.min(Number(from.value) + 1, Math.max(1, stops.length - 1)));
  drawTimetable();
}
function timetableMinutes(value, fallback) {
  const match = /^(\d{2}):([0-5]\d)(?::([0-5]\d))?(?:\s*\+(\d+))?$/.exec(value?.trim());
  if (!match || Number(match[1]) > 23) return fallback;
  return Number(match[4] || 0)*1440 + Number(match[1])*60 + Number(match[2]) + Number(match[3] || 0)/60;
}
// A shared platform has one physical stop but belongs to two different numbered runs.
// Match repeated platforms in route order before restricting the view to a station interval.
function dutyRuns(train, routeId, stops) {
  if (train.onRoute === false || !Array.isArray(train.duty?.stops) || train.duty.nextStopIndex >= train.duty.stops.length) return [];
  const runs = [];
  let run;
  function add(id, number, platformId, minute, index) {
    if (id !== routeId || !number || !Number.isFinite(minute)) { run = null; return; }
    if (run?.number !== number) {
      run = {number, points:[]}; runs.push(run);
    }
    const last = run.points.at(-1);
    let row = last?.row ?? 0;
    if (last && last.index !== index) row++;
    while (row < stops.length && stops[row].platform.id !== platformId) row++;
    if (row === stops.length || (last && minute < last.minute)) { run = null; return; }
    const current = index === train.duty.nextStopIndex && number === trainNumber(train) && last?.index !== index;
    run.points.push({row, minute, current, index});
  }
  train.duty.stops.forEach((stop, i) => {
    const arrival = timetableMinutes(stop.arrival || stop.departure);
    const departure = timetableMinutes(stop.departure || stop.arrival);
    add(stop.routeId, stop.number, stop.platformId, arrival, i);
    add(stop.departureRouteId || stop.routeId, stop.departureNumber || stop.number, stop.platformId, departure, i);
  });
  return runs.filter(r => r.points.length && r.points[0].row !== r.points.at(-1).row);
}
function visibleRuns(runs, from, to, start, end) {
  const visible = [];
  for (const run of runs) {
    const points = run.points.filter(p => p.row >= from && p.row <= to);
    if (!points.length || points[0].row === points.at(-1).row) continue;
    // Shift the whole polyline, not individual stops: 23:59 → 00:02 +1 stays three minutes long.
    const day = Math.ceil((start - points.at(-1).minute)/1440);
    for (const shift of [day*1440, (day+1)*1440]) {
      if (points[0].minute + shift >= end || points.at(-1).minute + shift <= start) continue;
      visible.push({number:run.number, points:points.map(p => ({...p, minute:p.minute + shift, row:p.row - from}))});
    }
  }
  return visible;
}
function stationTravelMinutes(a, b) {
  const dx = a.x - b.x, dz = a.z - b.z;
  return Math.max(2, Math.round(Math.hypot(dx, dz) / 110) + 1);
}
function drawTimetable() {
  if (!timetableCtx || element('timetable-panel').hidden) return;
  const route = timetableRoute(), stops = routeStops(route);
  let from = Number(element('timetable-from')?.value || 0), to = Number(element('timetable-to')?.value || 1);
  if (to <= from) to = Math.min(stops.length - 1, from + 1);
  const selected = stops.slice(from, to + 1);
  const start = timetableMinutes(element('timetable-start')?.value, 480);
  let end = timetableMinutes(element('timetable-end')?.value, 1440); if (end <= start) end += 24 * 60;
  const runs = route ? trains.flatMap(t => dutyRuns(t, route.id, stops)) : [];
  const lines = visibleRuns(runs, from, to, start, end);
  const planned = runs.length > 0;
  const key = JSON.stringify([route?.id, selected, start, end, devicePixelRatio, planned, lines, live]);
  if (planned && timetableState.drawn === key) return;
  timetableState.drawn = key;
  const interval = `${selected[0]?.platform.name || ''} — ${selected.at(-1)?.platform.name || ''}`;
  const caption = element('timetable-caption');
  element('timetable-kind').textContent = planned ? '在途车次计划线' : '上行（示意）';
  element('timetable-down').hidden = planned;
  element('timetable-marker').textContent = planned ? '停靠站或下一站的计划时刻' : '当前在途列车';
  element('timetable-note').textContent = (planned
    ? '按运营时区绘制，水平段表示停站。圆点标记计划进度，不代表实际到达时刻。'
    : '暂无可用的在途车次计划。示意线按站间距离和默认间隔绘制，不代表实际时刻。') + '结束时间不晚于开始时间时跨至次日，可横向拖动。';
  caption.textContent = selected.length < 2 ? '请选择至少有两站的线路' : `${interval} · ${lines.length
    ? `计划车次 ${[...new Set(lines.map(l => l.number))].join('、')}` : '所选区间和时段内无计划线'}${live ? '' : ' · 未连接'}`;
  const rowHeight = 54, left = 132, top = 58, right = 42, bottom = 38;
  const chartWidth = Math.max(820, (end - start) * 3.6), w = left + chartWidth + right, h = top + selected.length * rowHeight + bottom;
  const ratio = devicePixelRatio || 1;
  if (timetableCanvas.width !== Math.floor(w*ratio) || timetableCanvas.height !== Math.floor(h*ratio)) {
    timetableCanvas.width = w * ratio; timetableCanvas.height = h * ratio;
    timetableCanvas.style.width = `${w}px`; timetableCanvas.style.height = `${h}px`;
  }
  timetableCtx.setTransform(ratio, 0, 0, ratio, 0, 0); timetableCtx.clearRect(0, 0, w, h);
  timetableCtx.fillStyle = '#111518'; timetableCtx.fillRect(0, 0, w, h);
  const xAt = minute => left + ((minute - start) / (end - start)) * chartWidth;
  timetableCtx.strokeStyle = '#34434a'; timetableCtx.lineWidth = 1;
  for (let minute = Math.ceil(start / 10) * 10; minute <= end; minute += 10) {
    const x = xAt(minute), major = minute % 60 === 0;
    timetableCtx.setLineDash(major ? [] : [5, 6]); timetableCtx.beginPath(); timetableCtx.moveTo(x, top - 18); timetableCtx.lineTo(x, h - bottom); timetableCtx.stroke();
    if (major || minute === start || end-start <= 90) {
      timetableCtx.fillStyle = '#dce8ed'; timetableCtx.font = '600 13px system-ui'; timetableCtx.textAlign = 'center';
      timetableCtx.fillText(`${String(Math.floor((minute % 1440) / 60)).padStart(2,'0')}:${String(minute % 60).padStart(2,'0')}${minute >= 1440 ? ' +1' : ''}`, x, 26);
    }
  }
  timetableCtx.setLineDash([]); timetableCtx.fillStyle = '#f0f5f6'; timetableCtx.font = '700 14px system-ui'; timetableCtx.textAlign = 'left'; timetableCtx.fillText(route?.name || '请选择线路', 12, 26, left-55);
  timetableCtx.strokeStyle = '#61737b'; timetableCtx.lineWidth = 1.2;
  selected.forEach((stop, i) => { const y = top + i * rowHeight; timetableCtx.beginPath(); timetableCtx.moveTo(left, y); timetableCtx.lineTo(w - right, y); timetableCtx.stroke(); timetableCtx.fillStyle = '#d6e3e7'; timetableCtx.font = '600 14px system-ui'; timetableCtx.textAlign = 'right'; timetableCtx.fillText(stop.platform.name, left - 14, y + 5); });
  if (selected.length < 2) return;
  timetableCtx.save();
  timetableCtx.beginPath(); timetableCtx.rect(left,top-24,chartWidth,h-top); timetableCtx.clip();
  if (planned) {
    drawPlannedLines(lines, start, xAt, top, rowHeight, w-right);
    timetableCtx.restore();
    return;
  }
  const segmentTimes = selected.slice(1).map((stop, i) => stationTravelMinutes(selected[i].platform, stop.platform));
  const total = segmentTimes.reduce((a,b) => a + b, 0);
  const drawLine = (departure, direction, color, dashed = false) => {
    let time = departure; const ys = direction === 'up' ? selected.map((_,i) => top + i*rowHeight) : selected.map((_,i) => top + (selected.length-1-i)*rowHeight);
    timetableCtx.beginPath(); timetableCtx.moveTo(xAt(time), ys[0]);
    ys.slice(1).forEach((y, i) => { time += segmentTimes[direction === 'up' ? i : selected.length - 2 - i]; timetableCtx.lineTo(xAt(time), y); });
    timetableCtx.strokeStyle = color; timetableCtx.lineWidth = 2; timetableCtx.setLineDash(dashed ? [5,4] : []); timetableCtx.stroke(); timetableCtx.setLineDash([]);
  };
  for (let departure = start - total; departure <= end; departure += 12) {
    if (departure + total >= start) drawLine(departure, 'up', '#48b7c8', false);
    if (departure + total >= start) drawLine(departure, 'down', '#ed8d55', false);
  }
  const now = new Date(); let current = now.getHours() * 60 + now.getMinutes() + now.getSeconds() / 60;
  if (current < start) current += 1440;
  for (const train of trains) {
    if (!live || train.onRoute === false || !route || trainRoute(train) !== route.name) continue;
    let nearest = 0, distance = Infinity; selected.forEach((stop, i) => { const dx = train.x-stop.platform.x, dz=train.z-stop.platform.z, d=dx*dx+dz*dz; if(d<distance){distance=d; nearest=i;} });
    if (current >= start && current <= end && distance < 2500) {
      const x = xAt(current), y = top+nearest*rowHeight;
      timetableCtx.fillStyle = '#ffe36e'; timetableCtx.strokeStyle = '#171b1d'; timetableCtx.lineWidth = 2;
      timetableCtx.beginPath(); timetableCtx.arc(x,y,5,0,Math.PI*2); timetableCtx.fill(); timetableCtx.stroke();
      const number = trainNumber(train);
      if (number) {
        timetableCtx.textAlign = x < w-right-100 ? 'left' : 'right';
        timetableCtx.fillText(number,x,y-9);
      }
    }
  }
  timetableCtx.restore();
  caption.textContent = `${interval} · 示意运行图 · 约 ${total} 分钟`;
}
function drawPlannedLines(lines, start, xAt, top, rowHeight, right) {
  const ctx = timetableCtx;
  ctx.lineWidth = 2; ctx.font = 'bold 13px system-ui'; ctx.textAlign = 'left';
  for (const {points,number} of lines) {
    ctx.beginPath();
    for (const p of points) ctx.lineTo(xAt(p.minute), top+p.row*rowHeight);
    ctx.strokeStyle = '#48b7c8'; ctx.stroke();
    const marker = live && points.find(p => p.current);
    if (marker) {
      ctx.fillStyle = '#ffe36e'; ctx.beginPath();
      ctx.arc(xAt(marker.minute), top+marker.row*rowHeight, 5, 0, Math.PI*2); ctx.fill();
    }
    const first = points.find(p => p.minute >= start);
    const x = Math.min(xAt(first.minute)+4, right-ctx.measureText(number).width-4), y = top+first.row*rowHeight-7;
    ctx.strokeStyle = '#111518'; ctx.lineWidth = 4; ctx.strokeText(number,x,y);
    ctx.fillStyle = '#a2f5ff'; ctx.fillText(number,x,y); ctx.lineWidth = 2;
  }
}
function openTimetable() { syncTimetableRoutes(); element('timetable-panel').hidden = false; element('timetable').setAttribute('aria-expanded','true'); drawTimetable(); }
element('timetable')?.addEventListener('click', openTimetable);
element('timetable-close')?.addEventListener('click', () => { element('timetable-panel').hidden = true; element('timetable').setAttribute('aria-expanded','false'); });
element('timetable-route')?.addEventListener('change', syncTimetableStops);
element('timetable-from')?.addEventListener('change', drawTimetable);
element('timetable-to')?.addEventListener('change', drawTimetable);
element('timetable-form')?.addEventListener('submit', event => { event.preventDefault(); drawTimetable(); });
for (const id of ['timetable-start','timetable-end']) element(id)?.addEventListener('change', drawTimetable);
timetableCanvas?.addEventListener('pointerdown', event => { timetableState.dragging = { id: event.pointerId, x: event.clientX, scroll: timetableCanvas.parentElement.scrollLeft }; timetableCanvas.setPointerCapture(event.pointerId); });
timetableCanvas?.addEventListener('pointermove', event => { if (timetableState.dragging?.id !== event.pointerId) return; timetableCanvas.parentElement.scrollLeft = timetableState.dragging.scroll - (event.clientX - timetableState.dragging.x); });
timetableCanvas?.addEventListener('pointerup', event => { if (timetableState.dragging?.id === event.pointerId) timetableState.dragging = null; });
timetableCanvas?.addEventListener('pointercancel', () => { timetableState.dragging = null; });
window.addEventListener('resize', drawTimetable);









// The server owns service days, path generation, vehicle assignment and the revision.
const planEl = element;
const planState = {key: '', snapshot: null, groups: [], dirty: false, busy: false, generation: 0};
const planLabels = {SCHEDULED:'待发',WAITING_VEHICLE:'等待车底',CLAIMED:'已认领',RUNNING:'运行中',RETURNING:'回库中',COMPLETED:'已完成',BLOCKED:'异常',SKIPPED:'未发'};
const planKey = () => `${element('dimension').value}|${element('plan-depot').value}`;
const planNote = message => { element('plan-issues').textContent = message; };
const groupLine = g => `${g.time}+${g.numbers.join('/')}`;
const groupId = () => Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-');
function parsePlanLine(text) {
  if (!/^(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d\+[^+]+$/.test(text)) throw Error('请输入 HH:mm:ss+车次号/车次号');
  const numbers = text.slice(9).split('/').map(n => n.trim());
  if (numbers.some(n => !n)) throw Error('车次号不能为空');
  return {time:text.slice(0,8), numbers};
}
function syncPlanDepots() {
  const select = element('plan-depot');
  const previous = select.value;
  select.replaceChildren(...depots.map(d => new Option(`${d.name || '车厂'} · ${d.id}`,d.id)));
  if (depots.some(d => d.id === previous)) select.value = previous;
  if (planState.key !== planKey()) resetPlan();
}
function resetPlan() {
  Object.assign(planState,{key:planKey(),snapshot:null,groups:[],dirty:false,busy:false,generation:planState.generation+1});
  element('plan-line').value = '';
  element('plan-mode').textContent = '未加载';
  element('plan-meta').textContent = element('plan-tasks').textContent = '';
  element('plan-switch').hidden = element('plan-editor').hidden = true;
  planNote('');
}
function planSummary(t) {
  return [t.day,planLabels[t.state] || '运行中',t.number,t.message].filter(Boolean).join(' · ');
}
function showTasks(tasks) {
  const byId = new Map();
  for (const t of tasks) {
    if (!byId.has(t.id)) byId.set(t.id,[]);
    byId.get(t.id).push(t);
  }
  for (const row of element('plan-table').tBodies[0].rows) {
    const matches = byId.get(row.dataset.group) || [];
    row.cells[2].textContent = matches.map(planSummary).join('\n') || '—';
    for (const step of row.querySelectorAll('[data-step]')) step.classList.toggle('executing', matches.some(t => t.state==='RUNNING' && t.index===Number(step.dataset.step)));
  }
  element('plan-tasks').textContent = tasks.filter(t => t.vehicle && ['RUNNING','RETURNING','CLAIMED'].includes(t.state)).map(t => `${planSummary(t)} · 车辆 ${t.vehicle}`).join('\n');
}
function showPlan(v) {
  Object.assign(planState,{snapshot:v,groups:structuredClone(v.groups),dirty:false});
  const grouped = v.currentMode==='TIMETABLED';
  element('plan-mode').textContent = grouped ? '按车次运行' : '按班次运行';
  element('plan-meta').textContent = `${v.name} · 版本 ${v.revision} · ${v.legacy ? '旧计划仍按固定侧线执行，保存并生效后转为自动分配。' : grouped ? '同组由同一车底依次执行，回库后释放。' : '使用 MTR 原生班次及编辑指令。'}`;
  element('plan-switch').hidden = !admin;
  element('plan-switch').textContent = grouped ? '切换为按班次运行' : '切换为按车次运行';
  element('plan-editor').hidden = !grouped;
  element('plan-zone').value = v.timezone;
  element('plan-zone').disabled = !admin;
  for (const id of ['plan-save','plan-add','plan-generator','plan-refresh','plan-validate']) element(id).hidden = !admin;
  renderPlan();
}
async function loadPlan(poll=false) {
  const depot=element('plan-depot').value, dimension=element('dimension').value;
  if (!depot || planState.busy) return;
  const key=planKey(), generation=++planState.generation;
  try {
    const v=await request(`timetable?dimension=${encodeURIComponent(dimension)}&depot=${encodeURIComponent(depot)}`);
    if (key!==planKey() || generation!==planState.generation) return;
    if (poll && planState.snapshot && (planState.dirty || planState.snapshot.revision===v.revision)) {
      planState.snapshot.tasks=v.tasks; showTasks(v.tasks);
      if (planState.snapshot.revision!==v.revision) planNote('其他窗口已修改计划，当前草稿未被覆盖，请重新读取。');
    } else { planNote(''); showPlan(v); }
  } catch(error) { if (generation===planState.generation) planNote(error.message); }
}
async function planPost(action,extra={}) {
  const v=planState.snapshot, key=planKey();
  if (!admin || !v || key!==planState.key || planState.busy) return;
  const generation=++planState.generation;
  planState.busy=true; element('plan-editor').inert=true;
  try {
    const result=await request('timetable',{dimension:element('dimension').value,depot:element('plan-depot').value,action,expectedRevision:v.revision,...extra});
    if (generation!==planState.generation || key!==planKey()) return;
    if (action!=='validate') { element('plan-line').value=''; showPlan(result); }
    planNote(action==='validate'?'校验通过':action==='apply'?'已保存并生效':'操作成功');
  } catch(error) { if (generation===planState.generation) planNote(error.message); }
  finally { if (generation===planState.generation) planState.busy=false; element('plan-editor').inert=false; }
}
function planButton(label,action) {
  const b=document.createElement('button'); b.type='button'; b.textContent=label;
  b.onclick=() => { action(); planState.dirty=true; renderPlan(); }; return b;
}
function renderPlan() {
  const {snapshot:v,groups}=planState;
  groups.sort((a,b) => a.time.localeCompare(b.time));
  const tbody=element('plan-table').tBodies[0]; tbody.replaceChildren();
  const template=element('plan-template'), previous=template.value;
  template.replaceChildren(...groups.map(g => new Option(groupLine(g),g.id)));
  if (groups.some(g=>g.id===previous)) template.value=previous;
  for (const g of groups) {
    const row=tbody.insertRow(); row.dataset.group=g.id;
    const cell=row.insertCell(), steps=row.insertCell(); row.insertCell();
    const line=document.createElement('input'); line.value=g.raw ?? groupLine(g); line.disabled=!admin;
    line.oninput=() => { g.raw=line.value; planState.dirty=true; };
    line.onchange=() => {
      try { Object.assign(g,parsePlanLine(line.value)); delete g.raw; planNote('');
        steps.querySelectorAll('strong').forEach((label,i)=>label.textContent=g.numbers[i] || '?');
      } catch(error) { planNote(error.message); }
    };
    cell.append(line,document.createElement('br'),`${g.numbers.length} 车次 / ${g.routeIds.length} 任务 `);
    if (admin) cell.append(planButton(g.enabled?'停用':'启用',()=>g.enabled=!g.enabled),planButton('删除组',()=>groups.splice(groups.indexOf(g),1)));
    else if (!g.enabled) cell.append('停用');
    g.routeIds.forEach((id,i,ids) => {
      const step=document.createElement('div'), label=document.createElement('strong'), select=document.createElement('select');
      step.dataset.step=String(i); label.textContent=g.numbers[i] || '?';
      select.add(new Option(id?'线路已失效':'请选择线路',''));
      for (const c of v.choices) select.add(new Option(`${c.name} · ${c.id}`,c.id));
      select.value=v.choices.some(c=>c.id===id)?id:''; select.disabled=!admin;
      select.onchange=()=>{ ids[i]=select.value; planState.dirty=true; };
      step.append(label,select);
      const move=j=>{ if(j>=0 && j<ids.length) [ids[i],ids[j]]=[ids[j],ids[i]]; };
      if(admin) step.append(planButton('↑',()=>move(i-1)),planButton('↓',()=>move(i+1)),planButton('×',()=>ids.splice(i,1)));
      steps.append(step);
    });
    if(admin) steps.append(planButton('+ 添加交路',()=>g.routeIds.push('')));
  }
  showTasks(v.tasks);
}
function addPlanLine() {
  const input=element('plan-line');
  planState.groups.push({...parsePlanLine(input.value),id:groupId(),enabled:true,routeIds:[]});
  input.value=''; planState.dirty=true; renderPlan();
}
element('plan-add').onsubmit=e=>{ e.preventDefault(); try { addPlanLine(); planNote(''); } catch(error){ planNote(error.message); } };
element('plan-generator').onsubmit=e=>{
  e.preventDefault();
  const template=planState.groups.find(g=>g.id===element('plan-template').value);
  if (!template?.routeIds.length || template.routeIds.includes('')) return planNote('请先配置模板组的实际交路。');
  const start=element('plan-first').valueAsNumber/1000, count=element('plan-count').valueAsNumber, interval=element('plan-interval').valueAsNumber;
  if (start+(count-1)*interval>=86400) return planNote('批量生成不能超出当前运营日。');
  let next=element('plan-start').valueAsNumber;
  for(let i=0;i<count;i++) {
    const time=new Date((start+i*interval)*1000).toISOString().slice(11,19);
    const numbers=template.routeIds.map(()=>element('plan-prefix').value+next++);
    planState.groups.push({id:groupId(),time,numbers,enabled:true,routeIds:[...template.routeIds]});
  }
  planState.dirty=true; renderPlan(); planNote('已生成草稿，请检查并保存。');
};
for (const action of ['apply','validate']) element(action==='apply'?'plan-save':'plan-validate').onclick=()=>{
  try {
    if (element('plan-line').value) addPlanLine();
    const seen=new Set();
    for(const g of planState.groups) {
      parsePlanLine(g.raw ?? groupLine(g));
      const gap=g.numbers.length-g.routeIds.length;
      if(gap) throw Error(`${g.time} 缺少 ${Math.abs(gap)} ${gap>0?'条交路任务':'个车次号'}`);
      for(const n of g.numbers) { if(seen.has(n)) throw Error(`运营日内重复车次号：${n}`); seen.add(n); }
    }
    void planPost(action,{timezone:element('plan-zone').value,groups:planState.groups});
  } catch(error) { planNote(error.message); }
};
element('plan-zone').oninput=element('plan-line').oninput=()=>planState.dirty=true;
element('plan-switch').onclick=()=>{
  if(confirm('切换运行模式将清除本车厂的发车时间、交路指令及未发车计划。已在线的列车将完成原任务后回库，无限循环列车将强制回库。是否继续？'))
    void planPost('switch',{mode:planState.snapshot.currentMode==='ORDINARY'?'TIMETABLED':'ORDINARY',confirmed:true});
};
element('plan-refresh').onclick=()=>planState.dirty?planNote('请先保存修改。'):planPost('refresh');
element('plan-load').onclick=()=>{ if (!planState.dirty || confirm('丢弃修改并重新读取？')) { element('plan-line').value='';void loadPlan(); } };
element('plan-depot').onchange=()=>{
  if(planState.dirty && !confirm('丢弃本地修改并切换车厂？')) { element('plan-depot').value=planState.key.split('|').at(-1); return; }
  resetPlan();void loadPlan();
};
element('timetable-settings').ontoggle=()=>{ if(element('timetable-settings').open) { syncPlanDepots();void loadPlan(true); } };
setInterval(()=>{ if(element('timetable-settings').open) void loadPlan(true); },5000);
