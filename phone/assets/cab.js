'use strict';
const $ = id => document.getElementById(id);
const bridge = window.AndroidCab;
const version = bridge.version();
$('version').textContent = 'v' + version;
const hosts = new Map();
const sprites = {};
let pendingRoute = null, activePage = null;
let frame, lastUpdate = 0, pointer = null, requested = 0, routeKey = '', planKey = '', planSelected = 0;
const colors = ['#28c56b', '#ffc000', '#ff5757', '#959da7'];
const aspects = ['绿·开放', '黄·注意', '红·占用', '无信号'];
const notch = n => n === -8 ? 'EB' : n < 0 ? 'B' + -n : n > 0 ? 'P' + n : 'N';
const track = $('track');
const minNotch = Number(track.getAttribute('aria-valuemin'));
const maxNotch = Number(track.getAttribute('aria-valuemax'));
const intervals = maxNotch - minNotch;
const offset = n => (maxNotch - n) * 100 / intervals + '%';
const fresh = () => frame && performance.now() - lastUpdate < 1200;
const enabled = () => fresh() && !frame.lock && frame.reading;

function connect(ip) {
    if (!/^(\d{1,3}\.){3}\d{1,3}$/.test(ip)) {
        $('message').textContent = '请输入电脑局域网 IPv4 地址';
        return;
    }
    $('browse').hidden = true;
    $('pair').hidden = false;
    $('peer').textContent = ip;
    $('pairHint').hidden = true;
    $('code').textContent = '连接中';
    bridge.connect(ip);
}
$('manual').onsubmit = e => { e.preventDefault(); $('address').blur(); connect($('address').value.trim()); };
$('cancel').onclick = $('drop').onclick = () => bridge.cancel();
function listHosts() {
    for (const [ip, host] of hosts) {
        if (performance.now() - host.time > 6500) { host.button.remove(); hosts.delete(ip); }
    }
}
function found(text) {
    const [ip, remote] = text.split(' ');
    if (!remote || !/^\d+\.\d+\.\d+$/.test(remote)) return;
    const button = hosts.has(ip) ? hosts.get(ip).button : document.createElement('button');
    button.textContent = ip;
    const label = document.createElement('span');
    label.textContent = remote === version ? '连接  ›' : '需 v' + remote;
    button.disabled = remote !== version;
    button.onclick = () => connect(ip);
    button.append(label);
    if (!button.parentNode) $('hosts').append(button);
    hosts.set(ip, {time: performance.now(), button});
}
window.receiveCab = (event, value) => {
    if (event === 'host') found(value);
    if (event === 'pair') {
        $('pairHint').hidden = false;
        $('code').textContent = '/lccmtr bind ' + value;
    }
    if (event === 'offline') {
        frame = pointer = pendingRoute = activePage = null;
        routeKey = '';
        for (const id of ['branches','timeline','train']) $(id).scrollTop = 0;
        $('connect').hidden = $('browse').hidden = false;
        $('cab').hidden = $('pair').hidden = true;
        $('message').textContent = value || '已断开，请重新选择游戏客户端。';
    }
    if (event === 'frame') {
        const next = JSON.parse(value);
        if (!frame || next.generation !== frame.generation || next.lock) pointer = pendingRoute = null;
        if (pendingRoute && (next.selected === pendingRoute.index || performance.now() > pendingRoute.expires)) pendingRoute = null;
        frame = next;
        lastUpdate = performance.now();
        $('connect').hidden = true;
        $('cab').hidden = false;
        render();
    }
};
setInterval(() => { listHosts(); if (frame && !fresh()) { pointer = null; render(); } }, 300);

// Same logical positions, sprite dimensions and MiSans faces as MtrDriverHud.
for (const name of ['base','plate','lamp_red','lamp_yellow','lamp_green','lamp_stop','lamp_error','drive']) {
    const image = sprites[name] = new Image();
    image.onload = () => {
        if (name === 'base') $('standby').getContext('2d').drawImage(image,0,0,1111,175);
        if (frame) render();
    };
    image.src = name === 'drive' ? 'mtr_drive_hud_base.png' : 'mtr_signal_hud_' + name + '.png';
}
function sprite(ctx, name, x, y, w, h) {
    if (sprites[name].naturalWidth) ctx.drawImage(sprites[name], x, y, w, h);
}
function text(ctx, value, x, y, size, color, width, align='center', bold=false) {
    ctx.font = `${bold ? 'bold ' : ''}${size}px Mi,sans-serif`;
    ctx.textBaseline = 'middle'; ctx.textAlign = align; ctx.fillStyle = color;
    ctx.fillText(String(value), x, y, width);
}
function signals(f) {
    const ctx = $('signal').getContext('2d');
    ctx.clearRect(0,0,1111,175);
    sprite(ctx,'base',0,0,1111,175);
    if (!fresh() || !f.reading) return;
    if (!f.error && f.aspect === 2) sprite(ctx,'lamp_red',33,22,124,130);
    if (!f.error && f.aspect === 1) sprite(ctx,'lamp_yellow',190,22,124,130);
    if (!f.error && f.aspect === 0) sprite(ctx,'lamp_green',346,22,124,130);
    if (f.stop) sprite(ctx,'lamp_stop',453,22,224,130);
    if (f.error) sprite(ctx,'lamp_error',660,22,124,130);
    if (f.error || f.info) {
        sprite(ctx,'plate',818,22,241,130);
        text(ctx, f.error || f.info, 938.5,87, f.error ? 50 : 86,'#101010',223,'center',!f.error);
    }
}
function display(f) {
    const ctx = $('hud').getContext('2d');
    ctx.setTransform(2,0,0,2,0,0); ctx.clearRect(0,0,552,304);
    sprite(ctx,'drive',0,0,552,304);
    const white='#fff', red='#bf0000', orange='#ee822f', blue='#4773cb', yellow='#ffc000';
    function pill(x,y,w,h,r,color=white) {
        ctx.fillStyle=color; ctx.beginPath(); ctx.moveTo(x+r,y);
        ctx.arcTo(x+w,y,x+w,y+h,r); ctx.arcTo(x+w,y+h,x,y+h,r);
        ctx.arcTo(x,y+h,x,y,r); ctx.arcTo(x,y,x+w,y,r); ctx.fill();
    }
    const r=f.reading;
    if (!r) { text(ctx,'等待驾驶数据',276,152,32,white,430); return; }
    const over=r.speed>f.limit+1, severe=over && r.speed>f.limit*1.2;
    const stopped=r.mode.includes('停车') || (r.speed<0.5 && f.doors>0), brake=r.power<0;
    const shunt=r.mode.includes('调车');
    text(ctx,Number(r.speed.toFixed(1)),18,48.5,67,severe?red:over?yellow:white,82,'left');
    pill(103,23,64,36,8,'#f00'); pill(107,27,56,28,5);
    text(ctx,f.limit,135,41,27,'#f00',52,'center',true);
    text(ctx,'KM/H',113,67,16,white,56,'left');
    pill(332,16,111,64,14);
    text(ctx,over?'超速':stopped?'停车':brake?'制动':'运行',387.5,48,46,severe?red:over?yellow:stopped||brake?orange:blue,101);
    if (stopped) { pill(451,16,80,64,14,red); pill(455,20,72,56,10,'#bfbfbf'); }
    else { pill(451,16,80,64,14); text(ctx,notch(r.power),491,48,46,brake?orange:blue,74); }
    if (stopped && r.meters<0) { pill(333,91,110,27,8); text(ctx,'临时停车',388,104,20,yellow,102); }
    if (r.mode.includes('ATO')) { pill(451,90,80,28,8); text(ctx,'ATO',491,104,26,'#00ac47',74); }
    else if (shunt || r.mode.includes('手动')) { pill(451,125,80,29,8); text(ctx,'手动驾驶',491,139,16,yellow,74); }
    for (let i=0;i<2;i++) if (!f.doors || f.side!==2-i) {
        pill(21+i*84,147,81,29,8); text(ctx,i?'右门开':'左门开',61.5+i*84,160,19,'#07b254',75);
    }
    const values=[r.routeName,shunt?r.nextStation:r.target,r.currentStation,r.nextStation];
    ['线路名',shunt?'前方车站':'开往','本站','下一站'].forEach((label,i) => {
        text(ctx,label,24,191+i*28,24,white,i?116:80,'left');
        text(ctx,values[i]||'—',i?144:107,191+i*28,24,white,i?392:430,'left');
    });
}

function command(action,value=0,text='') {
    if (!enabled()) return;
    const suffix = text === '' ? '' : ':' + String(text).replaceAll(':','：');
    bridge.command(`${frame.generation}:${action}:${value}${suffix}`);
}
for (const action of ['shunt','reverse','line','ato']) $(action).onclick=()=>command(action);
$('confirm').onclick=()=>command('confirm',pendingRoute ? pendingRoute.index : frame.selected);
$('setDestination').onclick=()=>command('plan-destination',0,$('destination').value.trim());
$('planUndo').onclick=()=>command('plan-undo');
$('planClear').onclick=()=>command('plan-clear');
$('planConfirm').onclick=()=>command('plan-confirm');
$('planAdd').onclick=()=>command('plan-add',planSelected);
$('neutral').onclick=()=>command('notch',0);
$('eb').onclick=()=>command('notch',-8);
const direction = o => o.angle === 0 ? '直线' : o.angle < 0 ? '左切' : '右切';
const distance = meters => meters >= 0 ? Math.round(meters) + ' m' : '—';
const tabs = Array.from($('tabs').children);
function showPage(id) {
    activePage = id;
    if (frame) routes(frame);
}
for (const tab of tabs) tab.onclick = () => showPage(tab.getAttribute('aria-controls'));
$('ahead').onclick = () => showPage('preview');

function element(tag, cls, value) {
    const el = document.createElement(tag);
    el.className = cls;
    if (value !== undefined) el.textContent = value;
    return el;
}
function updateText(el, value) {
    if (el.textContent !== value) el.textContent = value;
}
function emptyPage(el, message) {
    el.classList.toggle('empty', !!message);
    if (message) updateText(el, message);
    else if (!el.childElementCount) el.textContent = '';
    return !!message;
}
function routes(f) {
    // Only use the automatic page until the driver makes an explicit choice.
    const page = activePage || (f.options.length ? 'choices' : 'preview');
    for (const tab of tabs) {
        const id = tab.getAttribute('aria-controls');
        $(id).hidden = page !== id;
        tab.setAttribute('aria-pressed', String(page === id));
    }
    const invalid = !fresh() ? '数据超时' : !f.reading ? '等待数据' : f.error;
    const ahead = !invalid && f.preview.find(item => item.signal >= 0 && item.signal <= 2);
    updateText($('nearest'), invalid || (ahead ? aspects[ahead.signal] : '无信号'));
    $('nearest').style.color = invalid ? colors[2] : colors[ahead ? ahead.signal : 3];
    updateText($('signalDistance'), ahead ? distance(ahead.distance) : '—');
    updateText($('count'), f.options.length ? String(f.options.length) : '');
    const selected = pendingRoute ? pendingRoute.index : f.selected;
    const chosen = f.options[selected];
    updateText($('confirm'), chosen ? `确认 ${selected+1}·${direction(chosen)}` : '确认进路');
    planRoutes(f, invalid);
    if (page === 'choices') branches(f, selected, chosen, invalid);
    if (page === 'preview') signalPage(f.preview, invalid);
    if (page === 'train') trainPage(f);
}
function planDirection(o) {
    return direction(o) + ' · ' + Math.round(o.remaining) + ' m · ' + o.speed + ' km/h';
}
function planRoutes(f, invalid) {
    const p = f.routePlan || {committed:false,destination:'',junction:'',steps:[],choices:[]};
    const steps = p.steps || [], choices = p.choices || [];
    if (planSelected >= choices.length) planSelected = Math.max(0, choices.length - 1);
    const hasPlan = steps.length || p.destination || p.committed;
    updateText($('planState'), p.committed ? '已确认 · 自动接续' : hasPlan ? `草稿 ${steps.length} 项` : '未建立');
    $('planState').style.color = p.committed ? '#6dff9d' : '#ffcb69';
    const stepList = $('planSteps');
    const stepKey = f.generation + ':' + steps.map(s => s.junction + '>' + s.destination).join(';');
    if (planKey !== stepKey) {
        planKey = stepKey;
        stepList.textContent = '';
        steps.forEach((step, i) => {
            const item = element('div','planStep',`${i + 1}. ${step.angle === 0 ? '直线' : step.angle < 0 ? '左切' : '右切'} → ${step.destination}`);
            stepList.append(item);
        });
        if (!steps.length) stepList.append(element('div','planEmpty','尚未加入道岔，点击下方选项开始规划'));
    }
    const choiceList = $('planChoices');
    const choiceKey = f.generation + ':' + choices.map(o => o.destination).join(';');
    if (choiceList.dataset.key !== choiceKey) {
        choiceList.dataset.key = choiceKey;
        choiceList.textContent = '';
        choices.forEach((o, i) => {
            const button = element('button','planBranch');
            button.append(element('b','',`${i + 1}. ${planDirection(o)}`), element('small','',aspects[o.signal]));
            button.onclick = () => { planSelected = i; planRoutes(frame, invalid); };
            choiceList.append(button);
        });
        if (!choices.length) choiceList.append(element('div','planEmpty','暂无可预选道岔'));
    }
    choices.forEach((o, i) => {
        const button = choiceList.children[i];
        if (!button || !button.classList.contains('planBranch')) return;
        button.classList.toggle('selected', i === planSelected);
        button.disabled = !enabled() || !f.reading || f.reading.mode !== '手动调车' || p.committed;
        updateText(button.firstElementChild, `${i + 1}. ${planDirection(o)}`);
        updateText(button.lastElementChild, aspects[o.signal]);
        button.lastElementChild.style.color = colors[o.signal];
    });
    if ($('destination') !== document.activeElement && $('destination').value !== (p.destination || ''))
        $('destination').value = p.destination || '';
    const manual = enabled() && f.reading && f.reading.mode === '手动调车';
    $('setDestination').disabled = !manual || p.committed;
    $('planAdd').disabled = !manual || p.committed || !choices.length;
    $('planUndo').disabled = !manual || p.committed || !steps.length;
    $('planClear').disabled = !manual || !hasPlan;
    $('planConfirm').disabled = !manual || p.committed || !steps.length;
}

function branches(f, selected, chosen, invalid) {
    const choices = $('branches');
    $('choices').firstElementChild.hidden = !!invalid || !chosen;
    if (emptyPage(choices, invalid || (!chosen && '暂无可选进路'))) {
        routeKey = '';
        return;
    }
    updateText($('junction'), '距道岔 ' + distance(chosen.remaining));
    updateText($('selection'), `已选 ${selected+1} / ${f.options.length}`);
    const key = f.generation + ':' + f.options.map(o => o.destination).join(';');
    const rebuilt = routeKey !== key;
    if (rebuilt) {
        routeKey = key;
        choices.textContent = '';
        f.options.forEach((o,i) => {
            const b = document.createElement('button');
            b.onclick = () => {
                if (key !== routeKey || !enabled() || frame.reading.mode !== '手动调车') return;
                // A fast confirmation must use the tapped branch, not an older server echo.
                pendingRoute = {index:i, expires:performance.now()+1200};
                command('select',i);
                routes(frame);
            };
            const speed = element('span','branchSpeed');
            speed.append(element('span',''),element('small','',' km/h'));
            b.append(element('span','turn'),speed,element('span','branchSignal'));
            choices.append(b);
        });
        choices.scrollTop = 0;
    }
    f.options.forEach((o,i) => {
        const b = choices.children[i], active = i === selected;
        b.disabled = !enabled() || f.reading.mode !== '手动调车';
        b.classList.toggle('selected',active);
        b.setAttribute('aria-pressed',String(active));
        updateText(b.children[0],direction(o));
        updateText(b.children[1].firstElementChild,String(o.speed));
        updateText(b.children[2],aspects[o.signal]);
        b.children[2].style.color = colors[o.signal];
    });
    // Reveal the initial selection once, without fighting manual scrolling on updates.
    if (rebuilt) choices.children[selected].scrollIntoView({block: 'nearest'});
}
function signalPage(items, invalid) {
    const list = $('timeline');
    if (emptyPage(list, invalid || (!items.length && '暂无前方信号'))) return;
    // Keep the scroll container and rows stable while receiving distance updates.
    let count = 0;
    items.forEach((item,i) => {
        const prev = items[i-1], labels = [];
        if (item.flags & 2) labels.push('道岔');
        if (item.label) labels.push(item.label);
        else if (item.flags & 4) labels.push('停靠点');
        else if ((item.flags & 1) && !(prev && prev.flags & 1)) labels.push('站台');
        if (prev && !labels.length && item.signal === prev.signal && item.limit === prev.limit) return;
        let row = list.children[count++];
        if (!row) {
            row = element('div','block');
            const aspect = element('div','aspect');
            aspect.append(element('span',''),element('small',''));
            row.append(element('span','meters'),aspect,element('b','limit'));
            list.append(row);
        }
        row.style.color = colors[item.signal];
        updateText(row.children[0],distance(item.distance));
        updateText(row.children[1].firstElementChild,aspects[item.signal]);
        updateText(row.children[1].lastElementChild,labels.join(' · '));
        updateText(row.children[2],item.limit > 0 ? String(item.limit) : '—');
    });
    while (list.childElementCount > count) list.lastElementChild.remove();
}
function trainPage(f) {
    const list = $('train'), r = f.reading;
    if (emptyPage(list, !fresh() ? '数据超时' : !r && '等待驾驶数据')) return;
    const doors = !f.doors ? '全部关闭' : f.side === 1 ? '左门开启' : f.side === 2 ? '右门开启' : '车门开启';
    const rows = [['目标距离',distance(r.meters)], ['线路',r.routeName], ['本站',r.currentStation],
        ['下一站',r.nextStation], ['运行目标',r.target], ['车门',doors], ['当前档位',notch(r.power)],
        ['当前限速',f.limit > 0 ? f.limit + ' km/h' : '—'], ['停车提示',f.stop ? '亮灯' : '未亮灯']];
    if (r.secondaryTarget) rows.push(['第二目标',r.secondaryTarget]);
    rows.forEach(([label,value],i) => {
        let row = list.children[i];
        if (!row) {
            row = element('div','datum');
            row.append(element('span','',label),element('b',''));
            list.append(row);
        }
        updateText(row.lastElementChild,value || '—');
    });
    while (list.childElementCount > rows.length) list.lastElementChild.remove();
}
function grip(n) {
    $('notch').textContent=notch(n);
    $('grip').style.top=offset(n);
    track.setAttribute('aria-valuenow',n);
    track.setAttribute('aria-valuetext',notch(n));
}
for (let n=maxNotch;n>=minNotch;n--) {
    const mark=document.createElement('div'); mark.style.top=offset(n);
    mark.textContent=notch(n); mark.style.color=n>0?'#85b4ff':n===0?'#fff':n===-8?'#ff6b60':'#ffaf66';
    const label=document.createElement('span'); label.textContent=n===maxNotch?'动力':n===0?'空挡':n===-7?'制动':'';
    mark.append(label); $('marks').append(mark);
}
function move(e) {
    if (!enabled() || pointer!==e.pointerId) return;
    const rect=track.getBoundingClientRect();
    const step = Math.round(intervals * (e.clientY - rect.top) / rect.height);
    const n = Math.min(frame.doors ? 0 : maxNotch, Math.max(minNotch, maxNotch - step));
    if (n!==requested) { requested=n; grip(n); command('notch',n); }
}
track.onpointerdown=e=>{
    if (!enabled() || pointer!==null) return;
    pointer=e.pointerId; requested=null; track.setPointerCapture(pointer); move(e);
};
track.onpointermove=move;
track.onpointerup=track.onpointercancel=track.onlostpointercapture=e=>{ if (pointer===e.pointerId) pointer=null; };
function render() {
    const f=frame, r=f.reading, ok=enabled(), stopped=ok && r.speed===0;
    const manual=ok && r.mode==='手动调车', frozen=ok && r.mode==='调车冻结';
    const notice=!fresh()?'连接超时，操作已锁定':f.lock||f.status;
    $('notice').hidden=!notice; $('notice').textContent=notice;
    $('mode').textContent=r?r.mode:'已连接';
    document.querySelectorAll('[data-control]').forEach(b=>b.disabled=!ok||frozen);
    $('shunt').textContent=manual?'冻结':frozen?'恢复':'调车';
    $('shunt').disabled=!stopped;
    $('reverse').disabled=!stopped||!manual;
    $('line').disabled=!stopped||!(manual||frozen);
    $('confirm').disabled=!manual||!f.options.length;
    $('ato').disabled=!ok||stopped||r.mode!=='手动驾驶'||!!f.doors;
    $('ato').classList.toggle('on',!!r && r.mode==='ATO运行');
    ['left','right'].forEach((id,i)=>{
        const open=f.doors>0 && (!f.side||f.side===i+1);
        $(id).classList.toggle('open',open);
        $(id).textContent=(open?'关':'开')+(i?'右门':'左门');
        $(id).disabled=!stopped||frozen||!!f.doors&&!open;
        $(id).onclick=()=>command(open?'close':'open',i+1);
    });
    track.style.pointerEvents=ok&&!frozen?'auto':'none';
    track.style.opacity=ok&&!frozen?'1':'.42';
    if (pointer===null) grip(r?r.power:0);
    signals(f); display(f); routes(f);
}
