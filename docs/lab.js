'use strict';

const $ = id => document.getElementById(id);
const repo = 'https://github.com/IRus/currently-secret-bug/blob/main/';
const algorithms = {
  MY:      {label:'MyMutex', name:'MyMutex', color:'#52647e', kind:'Атомарные списки', file:'main.kt#L52-L315'},
  GRAPH:   {label:'Graph', name:'GraphMutex', color:'#c55b1a', kind:'Монитор · BitSet'},
  LAZY:    {label:'Lazy', name:'LazyGraphMutex', color:'#007e67', kind:'Монитор · списки'},
  VERTEX:  {label:'Vertex', name:'VertexGraphMutex', color:'#b83e6f', kind:'Слоты · билеты'},
  HYBRID:  {label:'Hybrid', name:'LazyVertexGraphMutex', color:'#3469ce', kind:'Страницы · подписки'},
  STRIPED: {label:'Striped', name:'StripedVertexMutex', color:'#7145ca', kind:'Таблица и очередь'},
  LINKED:  {label:'Linked', name:'LinkedRequestMutex', color:'#08788c', kind:'Кольцевой список'},
  SEGMENT: {label:'Segment', name:'SegmentRequestMutex', color:'#896008', kind:'Сегменты по 32'}
};
const ids = Object.keys(algorithms);
const profiles = {KEYS:'8 ключей', MASKS:'Маски 1…7', HOT:'1 ресурс'};
const descriptions = {
  KEYS:'До восьми одновременных владельцев, по одному на ключ.',
  MASKS:'Маски 1…7 запрашивают от одного до трёх общих ресурсов.',
  HOT:'Все запросы конфликтуют. Войти может только один.'
};
const levels = [8,64,256,1024];
const durations = {c100:'100 нс',c1000:'1 мкс',c10000:'10 мкс',c100000:'100 мкс',d1:'delay(1)',d10:'delay(10)',d100:'delay(100)'};
const metrics = {
  ops_sec: ['Операций/с','Пропускная способность','оп/с',true],
  p50_ns: ['Ожидание p50','Медиана ожидания','нс',false],
  p99_ns: ['Ожидание p99','Долгое ожидание · p99','нс',false],
  bytes_op: ['Аллокации','Память на операцию','Б/оп',false],
  mean_waiting: ['В ожидании','В среднем ждут','корутин',false]
};
const cases = {
  'compatible-8': ['Совместимые ключи · 8 потоков','Каждый поток захватывает и сразу отпускает свой свободный ключ. У мьютекса 32 постоянных владельца, зарегистрированных через await.'],
  'compatible-4': ['Совместимые ключи · 4 потока','У каждого потока свой свободный ключ. Измеряется пара захват–освобождение на фоне 32 владельцев через await.'],
  'compatible-1': ['Совместимые ключи · 1 поток','Один поток захватывает и освобождает свободный ключ при 32 постоянных владельцах через await.'],
  'try-owners': ['Владельцы через try · 8 потоков','Все 32 владельца вошли через try. У Striped они остаются в таблице, у Hybrid занимают позиции в очереди. У каждого рабочего потока свой свободный ключ.'],
  'conflict-8': ['Отказ на 32-й проверке · 8 потоков','Все восемь потоков запрашивают занятый ключ. Порядок размещения 32 владельцев через await подобран так, чтобы конфликт встретился последним.'],
  'conflict-4': ['Отказ на 32-й проверке · 4 потока','Четыре потока запрашивают один занятый ключ. Он последний в порядке обхода 32 владельцев через await.'],
  'conflict-1': ['Отказ на 32-й проверке · 1 поток','Один поток запрашивает занятый ключ. Он последний в порядке обхода 32 владельцев через await.'],
  'independent-8': ['Независимые ключи · 8 потоков','Каждый поток захватывает и освобождает свой ключ на общем мьютексе. Постоянных владельцев нет.'],
  'rejected-8': ['Отказ на одном ключе · 8 потоков','Все потоки повторяют try для одного занятого ключа.'],
  'rotating-8': ['Отказ на 32 ключах · 8 потоков','Каждый поток циклически перебирает 32 занятых ключа со своей стартовой позиции. Все владельцы вошли через try.'],
  afterPeak: ['После пика в 1024 ключа','До замера один поток захватил 1024 ключа и освободил их в обратном порядке. Измеряем захват и освобождение одного ключа на том же мьютексе.'],
  uncontended: ['Пустой мьютекс','Один поток без конкурентов вызывает tryLockingBy и сразу освобождает полученный Lock.'],
  rejected: ['Повторный отказ · один ключ','Один поток удерживает ключ через try и снова запрашивает его.'],
  backlog: ['Цепочка из 128 запросов','После освобождения одного ключа 128 корутин входят по очереди.'],
  fanOut: ['128 пробуждений сразу','Один владелец блокирует 128 разных ключей. После освобождения могут войти все.'],
  shared: ['7 корутин · общий ключ','Семь корутин на Dispatchers.Default выполняют по 512 инкрементов под блокировкой одного ключа.'],
  distinct: ['7 корутин · разные ключи','У каждой корутины свой независимый ключ. Семь корутин выполняют по 512 инкрементов на Dispatchers.Default.'],
  masks: ['7 корутин · маски','Семь корутин используют пересекающиеся маски 1…7. У каждой по 512 инкрементов на Dispatchers.Default.']
};
const padCases={fresh:'Свободные ключи',drained32:'После пика 32',drained256:'После пика 256',drained1024:'После пика 1024',
  live32:'32 владельца',live256:'256 владельцев',live1024:'1024 владельца',rotating:'32 ключа · только отказы',mixed:'32 ключа · отказ через раз'};
const padLevels=['1','2','4','8','16'];
const bankSteps={
  middle:['Середина','Освободили ключи 9–16. Блок 1 теперь ведёт к блоку 3. Ключ 17 остался на месте.'],
  spare:['Запас','Освободили ключ 17. Блок 1 полон, поэтому пустой блок 3 остаётся в запасе.'],
  reuse:['Новый try','Ключ 18 занял место ключа 17. Выделять блок не пришлось.'],
  keep:['6 мест','Освободили ключи 18 и 1–6. В блоке 1 ещё два владельца, поэтому запас остаётся.'],
  tail:['7 мест','Освободили ключ 7. В блоке 1 свободны семь мест, и запасной блок отсоединяется.']
};
const trimUnits={ops_sec:'Скорость',bytes_op:'Аллокации'};
const defaults = {profile:'MASKS',duration:'c100',n:'1024',metric:'ops_sec',focus:'STRIPED',scale:'linear',
  bank:'middle',trimThreads:'1',trimUnit:'ops_sec',
  pad:'fresh',threads:'8',
  map:'best',rival:'STRIPED',base:'MY',test:'compatible-8',jmetric:'score',jf:'STRIPED',jb:'MY',workers:'1',unit:'ns_op',
  story:'0',step:'3',left:'GRAPH',right:'STRIPED'};
const allowed = {profile:Object.keys(profiles),duration:Object.keys(durations),n:levels.map(String),metric:Object.keys(metrics),
  bank:Object.keys(bankSteps),trimThreads:['1','8','16'],trimUnit:Object.keys(trimUnits),
  pad:Object.keys(padCases),threads:padLevels,
  focus:ids,scale:['linear','log'],map:['best','ratio'],rival:ids,base:ids,test:Object.keys(cases),jmetric:['score','alloc'],jf:ids,jb:ids,
  workers:['1','8'],unit:['ns_op','bytes_op'],story:['0','1','2','3','4','5','6'],step:Array.from({length:9},(_,i)=>String(i)),left:ids,right:ids};
const label=id=>algorithms[id].label;
const names=Object.fromEntries(ids.map(id=>[id,label(id)]));
const query = new URLSearchParams(location.search);
const state = {...defaults};
for(const key in defaults) if(allowed[key].includes(query.get(key))) state[key]=query.get(key);
if(state.base===state.rival)state.rival=ids.find(id=>id!==state.base);
function selectionUrl() {
  const url = new URL(location.href);
  for(const key in defaults){
    if(state[key]===defaults[key]) url.searchParams.delete(key);
    else url.searchParams.set(key,state[key]);
  }
  return url;
}
let lastSave=-Infinity, pendingSave;
function save(){
  // Coalesce bursts of changes to respect WebKit's History API rate limit.
  clearTimeout(pendingSave);
  const remaining=150-(performance.now()-lastSave);
  if(remaining>0){
    pendingSave=setTimeout(save,Math.ceil(remaining));
    return;
  }
  const url=selectionUrl();
  if(location.href===url.href)return;
  history.replaceState(null,'',url);
  lastSave=performance.now();
}
function jump(section){
  location.hash=section;
  $(section).scrollIntoView({block:'start'});
}
async function copySelection(id,section,reset){
  const url=selectionUrl();
  url.hash=section;
  try {
    await navigator.clipboard.writeText(url.href);
    const indicator=$(id).querySelector('span')||$(id);
    indicator.textContent='Скопировано';
    $(id).classList.add('copied');
    setTimeout(()=>{indicator.textContent=reset;$(id).classList.remove('copied')},2200);
  } catch { window.prompt('Ссылка на текущий выбор',url.href); }
}
$('share').onclick=()=>copySelection('share','results','Скопировать ссылку');
$('share-step').onclick=()=>copySelection('share-step','structures','Ссылка на шаг');
function options(obj){
  return Object.entries(obj).map(([v,label])=>`<option value="${v}">${label}</option>`).join('');
}
function segments(id,items,key,change) {
  $(id).innerHTML=Object.entries(items).map(([v,label])=>`<button type="button" data-value="${v}">${label}</button>`).join('');
  $(id).onclick=e=>{
    const button=e.target.closest('button');
    if(button) { state[key]=button.dataset.value; change(); }
  };
}
function mark(id,value) {
  for(const b of $(id).querySelectorAll('button')) b.setAttribute('aria-pressed',String(b.dataset.value===value));
}
function select(id,obj,key,change) {
  $(id).innerHTML=options(obj);
  $(id).value=state[key];
  $(id).onchange=e=>{state[key]=e.target.value;change()};
}
function fail(message) {
  $('error').hidden=false;
  $('error').textContent=message+' Обновите страницу или скачайте исходные данные.';
}
async function load(url,type='text') {
  const res=await fetch(url);
  if(!res.ok) throw Error(url+' '+res.status);
  return res[type]();
}
// The exported files have fixed identifiers and numeric fields without quoted commas.
function csv(source) {
  const [header,...rows]=source.trim().split(/\r?\n/);
  const fields=header.split(',');
  return rows.map(line=>{
    const values=line.split(',');
    if(values.length!==fields.length) throw Error('Incomplete CSV row');
    return Object.fromEntries(fields.map((f,i)=>[f,values[i]]));
  });
}
const group = (rows,key)=>{
  const groups=new Map();
  for(const row of rows){
    const k=key(row);
    if(!groups.has(k)) groups.set(k,[]);
    groups.get(k).push(row);
  }
  return groups;
};
function stats(values) {
  const x=values.map(Number).sort((a,b)=>a-b);
  if(!x.length || x.some(v=>!Number.isFinite(v)||v<0)) throw Error('Bad measurement');
  return {lo:x[0],hi:x.at(-1),v:(x[Math.floor(x.length/2)]+x[Math.floor((x.length-1)/2)])/2};
}
function number(x,decimals=0) {
  return x.toLocaleString('ru-RU',{maximumFractionDigits:decimals}).replace(/\s/g,' ');
}
function compact(x) {
  return x>=1e6?number(x/1e6,2)+' млн':x>=1e4?number(x/1e3,1)+' тыс.':number(x,x<10?2:1);
}
function fmt(x,metric,short=false) {
  if(metric==='p50_ns'||metric==='p99_ns'||metric==='mean_hold_ns'){
    const [factor,unit]=x>=1e9?[1e9,'с']:x>=1e6?[1e6,'мс']:x>=1e3?[1e3,'мкс']:[1,'нс'];
    return number(x/factor,short?2:3)+' '+unit;
  }
  if(metric==='mean_waiting')return number(x,x>0&&x<.1?4:2);
  if(metric==='bytes_op')return x<.01?'≈ 0':number(x,short?1:2);
  if(metric==='time')return number(x,2);
  return short?compact(x):number(x,x<1000?2:0);
}
const symbol=id=>`<span class="dot" style="--c:${algorithms[id].color}" aria-hidden="true"></span>`;
const dir=higher=>higher?'↑ Выше лучше':'↓ Ниже лучше';
const sorted=(rows,higher)=>rows.slice().sort((a,b)=>higher?b.v-a.v:a.v-b.v);
const overlap=(a,b)=>a.hi>=b.lo && b.hi>=a.lo;
let queue,jmh;
const qKey=(p,d,n,i)=>[p,d,n,i].join('-');
function prepareQueue(source) {
  const groups=group(csv(source),r=>qKey(r.profile,+r.cpu_ns?'c'+r.cpu_ns:'d'+r.delay_ms,r.clients,r.implementation));
  queue=new Map();
  for(const p of Object.keys(profiles)) for(const d of Object.keys(durations)) for(const n of levels) for(const id of ids){
    const key=qKey(p,d,n,id);
    const runs=groups.get(key);
    if(runs?.length!==(d.startsWith('c')?3:2)) throw Error(key);
    const values=Object.fromEntries([...Object.keys(metrics),'mean_hold_ns'].map(k=>[k,stats(runs.map(r=>r[k]))]));
    queue.set(key,{id,values,runs});
  }
}
function series(n=state.n,d=state.duration,profile=state.profile){
  return ids.map(id=>{
    const record=queue.get(qKey(profile,d,n,id));
    return {...record,...record.values[state.metric]};
  });
}
function rank(id,rows,metric,focus,onPick) {
  const max=Math.max(...rows.map(r=>r.hi),.01);
  const wasFocused=$(id).contains(document.activeElement);
  $(id).innerHTML=rows.map(r=>{
    const a=algorithms[r.id];
    const zero=metric==='bytes_op' && r.hi<.01;
    const hint=a.name+' · '+fmt(r.v,metric)+' ('+fmt(r.lo,metric)+' – '+fmt(r.hi,metric)+')';
    return `<button type="button" title="${hint}" aria-label="${hint}" aria-pressed="${focus===r.id}" class="r-row" style="--c:${a.color}" data-id="${r.id}">
      <span class="r-name">${symbol(r.id)}${a.label}</span>
      <span class="r-track"><span class="r-bar" style="width:${zero?0:r.v/max*100}%"></span>
      ${zero?'':`<span class="interval" style="left:${r.lo/max*100}%;width:${(r.hi-r.lo)/max*100}%"></span>`}</span>
      <span class="r-num">${fmt(r.v,metric,true)}</span></button>`;
  }).join('');
  $(id).onclick=e=>{const b=e.target.closest('button');if(b)onPick(b.dataset.id)};
  if(wasFocused) $(id).querySelector('[aria-pressed=true]').focus({preventScroll:true});
}
function table(headers,rows) {
  return `<table><thead><tr>${headers.map(x=>`<th scope="col">${x}</th>`).join('')}</tr></thead><tbody>${rows.join('')}</tbody></table>`;
}
function tr(id,cols,focus) {
  return `<tr class="${focus===id?'focus-row':''}"><td>${symbol(id)}${algorithms[id].name}</td>${cols.map(c=>`<td>${c}</td>`).join('')}</tr>`;
}
function compare(v,b,higher){
  const k=higher?v/b:b/v;
  if(!Number.isFinite(k)||k<=0) return '—';
  if(k<.005)return '&lt;0,01×';
  if(Math.abs(k-1)<.005)return '≈ 1×';
  return number(k,2)+'×';
}
function renderQ(){
  const m=state.metric;
  const [caption,title,,higher]=metrics[m];
  const rows=sorted(series(),higher);
  const [best,second]=rows;
  const current=rows.find(x=>x.id===state.focus);
  const base=rows.find(x=>x.id===state.base);
  $('baseline').value=state.base;
  mark('profile',state.profile);mark('levels',state.n);mark('metrics',m);
  $('duration').value=state.duration;
  $('rank-title').textContent=title+(m==='bytes_op'?' · Б/оп':'');
  $('direction').textContent=m==='mean_waiting'?'↓ Меньше ждут':dir(higher);
  $('q-desc').textContent=descriptions[state.profile];
  $('scale-desc').textContent=caption+' · '+durations[state.duration]+' · '+profiles[state.profile];
  rank('rank',rows,m,state.focus,id=>{state.focus=id;renderQ()});
  const message=overlap(best,second)?'Диапазоны двух лидеров пересекаются.':'Диапазоны двух лидеров не пересекаются.';
  const bestText=m==='mean_waiting'?'Меньше всего одновременных ожиданий у':'Лучшая медиана у';
  const unitText=m==='ops_sec'?' оп/с':m==='bytes_op'?' Б/оп':'';
  $('insight').innerHTML=`${bestText} <strong>${algorithms[best.id].name}</strong> · <b>${fmt(best.v,m)}${unitText}</b>. ${message}`;
  $('q-table').innerHTML=table(['Алгоритм','оп/с','p50','p99','Б/оп','Ждут','В секции','По запускам · '+caption],
    rows.map(r=>tr(r.id,[...Object.keys(metrics),'mean_hold_ns'].map(k=>fmt(r.values[k].v,k))
      .concat(r.runs.map(run=>fmt(+run[m],m)).join(' / ')),state.focus)));
  $('sample-count').textContent=`${algorithms[current.id].name} · входов по запускам · ${current.runs.map(r=>number(+r.samples)).join(' / ')}. Время в секции измерено по настенным часам. Столбец «Ждут» включает все незавершённые вызовы захвата.`;
  renderLines(current,base);
  renderCross();
  renderHeat();
  save();
}

function renderLines(current,base) {
  const values=levels.map(n=>series(n));
  const points=values.flat().map(r=>r.v);
  const max=Math.max(...points), min=Math.min(...points);
  const log=state.scale==='log' && min>0;
  $('log').disabled=min<=0;
  $('log').checked=log;
  const m=state.metric;
  const h=244, w=480, left=92, right=454, bottom=204;
  const step=Math.pow(10,Math.floor(Math.log10(Math.max(1e-6,max)/4)));
  const top=4*step*([1,1.25,1.5,2,2.5,3,4,5,6,7,8,9,10].find(v=>v*step*4>=max)||10);
  const high=log?Math.log10(max*1.1):top;
  const low=log?Math.log10(min*.9):0;
  const x=i=>left+i*(right-left)/3;
  const y=v=>bottom-189*((log?Math.log10(v):v)-low)/(high-low);
  const axis=Array.from({length:5},(_,i)=>{
    const value=low+(high-low)*i/4;
    const px=bottom-i*189/4;
    return `<path stroke="#dce2eb" stroke-dasharray="${i?'3 4':'0'}" d="M${left},${px}H${right}"/>
      <text x="${left-12}" y="${px+4}" text-anchor="end">${fmt(log?10**value:value,m,true)}</text>`;
  }).join('');
  const active=state.focus;
  const ticks=levels.map((n,i)=>`<g class="tick ${n===+state.n?'active':''}" role="button" tabindex="0" data-level="${n}" aria-label="${n} корутин" aria-pressed="${n===+state.n}">
      <rect x="${x(i)-26}" y="7" width="52" height="232" fill="${n===+state.n?'#edf0fb':'transparent'}" rx="6"/>
      <text x="${x(i)}" y="229" text-anchor="middle">${n}</text></g>`).join('');
  const oneLine=id=>{
    const a=algorithms[id];
    const visible=id===active || id===state.base;
    const coords=values.map((rows,i)=>[x(i),y(rows.find(r=>r.id===id).v)]);
    const path=coords.map(p=>p.join(',')).join(' ');
    const description=values.map((rows,i)=>levels[i]+' → '+fmt(rows.find(r=>r.id===id).v,m)).join(' · ');
    return `<g class="line-target" data-id="${id}" opacity="${visible?1:.64}"><title>${a.name} · ${description}</title>
      <polyline fill="none" stroke="${a.color}" stroke-width="${active===id?3.5:2}" stroke-linejoin="round" stroke-dasharray="${id===state.base?'6 4':'0'}" points="${path}"/>
      <polyline fill="none" stroke="transparent" stroke-width="9" points="${path}"/>
      ${coords.map(([cx,cy],i)=>`<circle cx="${cx}" cy="${cy}" r="${id===active?5:3.3}" fill="${a.color}" stroke="#fff" stroke-width="1.5">
        <title>${a.name} · ${levels[i]} → ${fmt(values[i].find(r=>r.id===id).v,m)}</title></circle>`).join('')}</g>`;
  };
  const ordered=ids.filter(id=>id!==active).concat(active);
  $('lines').innerHTML=`<svg viewBox="0 0 ${w} ${h}" aria-label="${metrics[m][1]} в зависимости от числа корутин" role="group">
      ${ticks}<g pointer-events="none">${axis}</g>${ordered.map(oneLine).join('')}</svg>
    <div class="trend-values">${values.map((rows,i)=>`<span>${levels[i]} → ${fmt(rows.find(r=>r.id===active).v,m)}</span>`).join('')}</div>`;
  const activate=e=>{
    const tick=e.target.closest('[data-level]');
    const line=e.target.closest('[data-id]');
    if(!tick&&!line)return;
    if(tick)state.n=tick.dataset.level;
    if(line)state.focus=line.dataset.id;
    renderQ();
    if(e.type==='keydown') $('lines').querySelector('.active').focus({preventScroll:true});
  };
  $('lines').onclick=activate;
  $('lines').onkeydown=e=>{if(['Enter',' '].includes(e.key)){e.preventDefault();activate(e)}};
  const diff=(current.v/base.v-1)*100;
  const versus=!Number.isFinite(diff)?'':Math.abs(diff)<.1?'разница меньше 0,1%':(diff>0?'+':'−')+number(Math.abs(diff),1)+'% к '+label(state.base);
  const detail=active===state.base?'базовый алгоритм':versus;
  $('scale-note').innerHTML=`${symbol(active)} <b>${algorithms[active].name}</b> · ${detail}. База — пунктир.`;
}
function renderHeat(){
  const m=state.metric, higher=metrics[m][3];
  const relative=state.map==='ratio';
  $('map-profile').value=state.profile;
  $('map-metric').value=m;
  mark('map-mode',state.map);
  $('rival-ctl').hidden=!relative;
  $('rival').value=state.rival;
  $('reference').value=state.base;
  const ref=label(state.base);
  $('map-help').textContent=relative?
    `${higher?label(state.rival)+' / '+ref:ref+' / '+label(state.rival)} · выше 1× — преимущество ${label(state.rival)}. Столбцы — число корутин.`:
    'Столбцы — число корутин. Нажмите ячейку для сравнения всех восьми алгоритмов.';
  const pair=(p,n,d)=>{
    const rows=sorted(series(n,d,p),higher);
    return relative?[rows.find(r=>r.id===state.rival),rows.find(r=>r.id===state.base)]:rows.slice(0,2);
  };
  function record(counts,a,b){
    const winner=(higher?a.v>b.v:a.v<b.v)?a:b;
    const key=overlap(a,b)?'uncertain':winner.id;
    counts.set(key,(counts.get(key)||0)+1);
    return key==='uncertain';
  }
  const counts=new Map();
  let html='<div class="row-label">Работа</div>'+levels.map(n=>`<div>${n}</div>`).join('');
  for(const [d,work] of Object.entries(durations)){
    html+=`<div class="row-label">${work}</div>`;
    for(const n of levels){
      const [a,b]=pair(state.profile,n,d);
      const ratio=higher?a.v/b.v:b.v/a.v;
      const color=relative?(!Number.isFinite(ratio)||Math.abs(ratio-1)<.01?'#8390a8':ratio>1?'#008962':'#cb5522'):algorithms[a.id].color;
      const muted=record(counts,a,b);
      const intensity=relative?Math.round(Math.min(32,6+Math.abs(Math.log2(ratio||1))*20)):muted?7:15;
      const detail=label(a.id)+' '+fmt(a.v,m)+' · '+label(b.id)+' '+fmt(b.v,m);
      const celltext=relative?compare(a.v,b.v,higher):label(a.id);
      const hint=work+' · '+n+' · '+detail+(muted?' · Диапазоны пересекаются':'');
      const current=state.duration===d && n===+state.n;
      html+=`<button type="button" data-n="${n}" data-duration="${d}" data-focus="${a.id}" aria-current="${current}" class="tile ${current?'current':''}"
          style="--c:${color};--tint:color-mix(in srgb,${color} ${intensity}%,white)" aria-label="${hint}" title="${hint}">
          <b>${relative?'':symbol(a.id)}${celltext}${muted?'*':''}</b><small>${fmt(a.v,m,true)}</small></button>`;
    }
  }
  $('heat').innerHTML=html;
  const overall=new Map(counts);
  for(const p of Object.keys(profiles).filter(p=>p!==state.profile))for(const d of Object.keys(durations))for(const n of levels){
    record(overall,...pair(p,n,d));
  }
  function distribution(name,tally){
    const parts=[...tally].sort(([a,x],[b,y])=>a==='uncertain'?1:b==='uncertain'?-1:y-x);
    const total=parts.reduce((sum,[,count])=>sum+count,0);
    const fill=k=>k==='uncertain'?'#dce2eb':algorithms[k].color;
    const title=k=>k==='uncertain'?'Есть пересечение':label(k);
    const stack=parts.map(([k,count])=>`<span style="flex:${count};background:${fill(k)}" title="${title(k)} · ${count}"></span>`).join('');
    const key=parts.map(([k,count])=>`<span><i class="dot" style="--c:${fill(k)}"></i> ${title(k)} <b>${count}</b></span>`).join('');
    return `<div><h3>${name} · ${total-(tally.get('uncertain')||0)} из ${total} без пересечения</h3>
      <div class="stack">${stack}</div><div class="key">${key}</div></div>`;
  }
  $('map-summary').innerHTML=distribution(profiles[state.profile],counts)+distribution('Все профили',overall);
  const notes=[];
  if(counts.has('uncertain'))notes.push('* Диапазоны измерений '+(relative?'двух алгоритмов':'двух лидеров')+' пересекаются.');
  if(relative)notes.push('Второе число — результат '+label(state.rival)+(m==='bytes_op'?' в Б/оп.':'.'));
  else if(m==='bytes_op')notes.push('Аллокации указаны в Б/оп.');
  $('heat-note').hidden=!notes.length;
  $('heat-note').textContent=notes.join(' ');
}
function initQueue(text){
  prepareQueue(text);
  segments('profile',profiles,'profile',renderQ);
  segments('levels',Object.fromEntries(levels.map(v=>[v,v])),'n',renderQ);
  segments('metrics',Object.fromEntries(Object.entries(metrics).map(([m,v])=>[m,v[0]])),'metric',renderQ);
  $('duration').innerHTML=['c','d'].map(key=>{
    const subset=Object.fromEntries(Object.entries(durations).filter(([id])=>id[0]===key));
    return `<optgroup label="${key==='c'?'CPU · активное ожидание':'Приостановка · мс'}">${options(subset)}</optgroup>`;
  }).join('');
  $('duration').onchange=e=>{state.duration=e.target.value;renderQ()};
  $('log').onchange=e=>{state.scale=e.target.checked?'log':'linear';renderQ()};
  select('map-profile',profiles,'profile',renderQ);
  select('map-metric',Object.fromEntries(Object.entries(metrics).map(([m,v])=>[m,v[0]])),'metric',renderQ);
  segments('map-mode',{best:'Лидер по медиане',ratio:'Сравнить пару'},'map',renderQ);
  function pair(changed) {
    if(state.base===state.rival){
      const other=changed==='base'?'rival':'base';
      state[other]=ids.find(id=>id!==state[changed]);
    }
    renderQ();
  }
  select('baseline',names,'base',()=>pair('base'));
  select('reference',names,'base',()=>pair('base'));
  select('rival',names,'rival',()=>pair('rival'));
  $('heat').onclick=e=>{
    const t=e.target.closest('button');
    if(!t)return;
    Object.assign(state,{n:t.dataset.n,duration:t.dataset.duration,focus:t.dataset.focus});
    renderQ();
    jump('results');
    $('rank').querySelector('[aria-pressed=true]').focus({preventScroll:true});
  };
  renderQ();
}
function renderJ(){
  const alloc=state.jmetric==='alloc';
  const runs=ids.map(id=>jmh.get(state.test+'-'+id));
  const rate=runs[0][0].unit==='ops/s';
  const key=alloc?'bytes_op':'value';
  const format=alloc?'bytes_op':rate?'ops_sec':'time';
  const rows=sorted(runs.map(group=>{
    const mean=k=>group.reduce((sum,r)=>sum+Number(r[k]),0)/group.length;
    const v=mean(key);
    const error=Number(group[0][alloc?'alloc_error':'error']);
    return {id:group[0].implementation,v,lo:Math.max(0,v-error),hi:v+error,error,score:mean('value'),bytes:mean('bytes_op'),allocError:+group[0].alloc_error,se:+group[0].error};
  }),rate&&!alloc);
  mark('j-mode',state.jmetric);
  $('j-mode').children[0].textContent=rate?'Операций/с':'Время на операцию';
  $('j-title').textContent=alloc?'Аллокации · Б/оп':rate?'Пропускная способность · оп/с':'Среднее время · нс/оп';
  $('j-direction').textContent=dir(rate&&!alloc);
  rank('j-rank',rows,format,state.jf,id=>{state.jf=id;renderJ()});
  const current=rows.find(r=>r.id===state.jf);
  if(state.jb===state.jf)state.jb=state.jf==='MY'?'STRIPED':'MY';
  $('j-base').value=state.jb;
  const base=rows.find(r=>r.id===state.jb);
  const unit=alloc?'Б/оп':rate?'оп/с':'нс/оп';
  $('j-label').textContent=['rejected','rejected-8','rotating-8'].includes(state.test)?'Цена отказа':state.test.startsWith('conflict')?'Поиск конфликта':state.test.startsWith('compatible')||['try-owners','independent-8'].includes(state.test)?'Параллельная регистрация':['uncontended','afterPeak'].includes(state.test)?'Быстрый путь':'Передача доступа';
  $('j-info').textContent=cases[state.test][1];
  const showValue=r=>`${symbol(r.id)} ${label(r.id)} · ${fmt(r.v,format)} ${unit}`;
  const diff=current.v-base.v;
  const magnitude=rate&&!alloc?compact(Math.abs(diff)):number(Math.abs(diff),2);
  const delta=(Math.abs(diff)<.01?'≈ 0':(diff>0?'+':'−')+magnitude)+' '+unit;
  $('j-compare').innerHTML=`<strong>${delta}</strong><p>${showValue(current)}</p><p>${showValue(base)}</p>`;
  $('j-limit').textContent=(overlap(base,current)?'Интервалы пересекаются.':'Интервалы не пересекаются.')+
    (alloc?' Ниже 0,01 Б/оп округляем до нуля.':'');
  $('j-table').innerHTML=table(['Алгоритм',rate?'оп/с':'нс/оп','± JMH','Б/оп','± Б/оп'],rows.map(r=>
    tr(r.id,[fmt(r.score,rate?'ops_sec':'time'),fmt(r.se,rate?'ops_sec':'time'),fmt(r.bytes,'bytes_op'),fmt(r.allocError,'bytes_op')],state.jf)));
  renderGrid(alloc);
  for(const button of $('findings').children)button.setAttribute('aria-pressed',String(button.dataset.test===state.test&&button.dataset.id===state.jf&&button.dataset.base===state.jb&&state.jmetric==='score'));
  save();
}
function initJmh(text){
  jmh=group(csv(text),r=>r.scenario+'-'+r.implementation);
  for(const test in cases)for(const id of ids)if(jmh.get(test+'-'+id)?.length!==8)throw Error(test+' '+id);
  select('j-case',Object.fromEntries(Object.entries(cases).map(([k,v])=>[k,v[0]])),'test',renderJ);
  segments('j-mode',{score:'Скорость',alloc:'Аллокации'},'jmetric',renderJ);
  select('j-base',names,'jb',()=>{
    if(state.jf===state.jb)state.jf=state.jb==='STRIPED'?'MY':'STRIPED';
    renderJ();
  });
  const mean=(test,id,key='value')=>jmh.get(test+'-'+id).reduce((sum,r)=>sum+Number(r[key]),0)/8;
  const findings=[
    ['compatible-8','STRIPED','MY','Совместимые ключи'],
    ['rejected-8','LINKED','SEGMENT','Отказ на одном ключе'],
    ['rotating-8','SEGMENT','LINKED','Отказ на 32 ключах']
  ];
  $('findings').innerHTML=findings.map(([test,id,base,title])=>{
    const ratio=mean(test,id)/mean(test,base);
    return `<button data-test="${test}" data-id="${id}" data-base="${base}"><span>${title} · 8 потоков</span>
      <b>${ratio>1?'+':''}${number((ratio-1)*100,1)}% оп/с</b>${label(id)} против ${label(base)}</button>`;
  }).join('');
  $('findings').onclick=e=>{
    const button=e.target.closest('button');
    if(!button)return;
    $('j-case').value=state.test=button.dataset.test;
    state.jmetric='score';
    state.jf=button.dataset.id;
    state.jb=button.dataset.base;
    renderJ();
    jump('jmh');
  };
  renderJ();
}
function forkMeans(rows,metric,count=6){
  const runs=group(rows,r=>r.round);
  if(runs.size!==count)throw Error('Missing JMH fork');
  return Array.from({length:count},(_,i)=>{
    const run=runs.get(String(i+1));
    if(run?.length!==5||new Set(run.map(r=>r.iteration)).size!==5)throw Error('Missing JMH iteration');
    return run.reduce((sum,r)=>sum+Number(r[metric]),0)/run.length;
  });
}
function trialBars(data,format){
  const max=Math.max(.01,...data.map(r=>r.hi));
  const scale=x=>x<.01?0:100*x/max;
  return data.map(({v,lo,hi})=>{
    const range=format(lo)+' — '+format(hi);
    return `<td title="${range}"><span>${format(v)}</span>
      <div class="trial-bar" aria-hidden="true" style="--v:${scale(v)}%;--lo:${scale(lo)}%;--hi:${scale(hi)}%"></div></td>`;
  }).join('');
}
function initRejections(text) {
  const scenarios={
    local:'Отказ · свой поток',
    foreign:'Отказ · другой поток',
    foreignLast:'Отказ · владелец в ячейке 7',
    rotating:'Отказ · 32 ключа по кругу',
    mixed:'Отказ и успех по очереди · 32 ключа',
    cycle:'Захват → отказ → освобождение',
    displaced:'Тот же цикл · первая ячейка занята другим ключом',
    occasional:'Цикл с занятой ячейкой и ещё два успешных захвата',
    compatible:'Свободный ключ у каждого потока',
    table:'Захват при 32 владельцах через try',
    afterMiss:'Захват после отказа · 32 занятых ключа',
    afterRotation:'Захват после отказов на двух разных ключах из 32',
    queue:'Захват при 32 владельцах через await',
    queueMiss:'Отказ на 32-й проверке в очереди'
  };
  const series=group(csv(text),r=>r.scenario+'-'+r.threads+'-'+r.variant);
  function sample(name,variant){
    return stats(forkMeans(series.get(name+'-'+state.workers+'-'+variant),state.unit));
  }
  function render(){
    mark('trial-threads',state.workers);
    mark('trial-unit',state.unit);
    const metric=state.unit==='ns_op'?'time':'bytes_op';
    const rows=[];
    for(const [name,title] of Object.entries(scenarios)){
      if(!series.has(name+'-'+state.workers+'-before'))continue;
      const data=['before','after','my'].map(variant=>sample(name,variant));
      const cells=trialBars(data,x=>fmt(x,metric));
      const nameInRow=name==='foreign'&&state.workers==='8'?'Отказ · владелец в ячейке 0':title;
      rows.push(`<tr><th scope="row">${nameInRow}</th>${cells}</tr>`);
    }
    $('trial-table').innerHTML=table([metric==='time'?'↓ нс/оп':'↓ Б/оп','До','После','MyMutex'],rows);
    $('trial-explain').textContent=state.workers==='8'
      ? 'После публикации проверка идёт от ячейки 0 к 7. До встречи с владельцем в конце таблицы потоки могут отозвать заявки друг друга. Повторные публикации увеличивают время и расход памяти.'
      : 'Два дополнительных успеха сбрасывают поиск в каждом цикле. В этом режиме Striped выделяет 216 Б за цикл — четыре заявки по 48 Б и 24 Б на состояние поиска.';
    save();
  }
  segments('trial-threads',{'1':'1 поток','8':'8 потоков'},'workers',render);
  segments('trial-unit',{ns_op:'Время',bytes_op:'Аллокации'},'unit',render);
  render();
}
function initBanks(frames){
  const steps=Object.keys(bankSteps);
  if(frames.length!==steps.length+1)throw Error('Missing bank snapshot');
  function render(){
    const i=steps.indexOf(state.bank);
    const before=frames[i],after=frames[i+1];
    const bases=before.map(b=>b.base);
    function lane(title,banks){
      const last=banks.at(-1).base;
      const cells=bases.map(base=>{
        const bank=banks.find(b=>b.base===base);
        if(!bank)return `<div aria-hidden="true" class="${base<last?'bank-bridge':'bank-gap'}"></div>`;
        const keys=bank.keys.map(k=>`<i class="${k?'taken':''}">${k||'·'}</i>`).join('');
        const live=bank.keys.filter(Boolean);
        const label=live.length?'Ключи '+live.join(', '):'Пустой блок';
        return `<div class="bank ${base<last?'linked':''}"><span>Блок ${base/8+1}</span>
          <div class="bank-slots" role="img" aria-label="${label}">${keys}</div></div>`;
      });
      return `<div class="bank-lane"><b>${title}</b>${cells.join('')}</div>`;
    }
    mark('bank-steps',state.bank);
    $('bank-chain').style.setProperty('--banks',bases.length);
    $('bank-chain').innerHTML=lane('До',before)+lane('После',after);
    $('bank-caption').textContent=bankSteps[state.bank][1];
    save();
  }
  segments('bank-steps',Object.fromEntries(steps.map(key=>[key,bankSteps[key][0]])),'bank',render);
  render();
}
function initShrink([text,layout,threshold,frames]){
  initBanks(frames);
  const cases={fresh:'Без пика',drained32:'После пика 32',drained256:'После пика 256',drained1024:'После пика 1024',
    last1024:'Остался последний из 1024',live8:'8 владельцев',live32:'32 владельца',live1024:'1024 владельца',
    rotating:padCases.rotating,mixed:padCases.mixed,burst32:'Повторные пики по 32',burst1024:'Повторные пики по 1024'};
  const records=group(csv(text),r=>[r.scenario,r.threads,r.variant].join('-'));
  const sizes=group(csv(layout),r=>r.variant);
  const bytes=id=>stats(sizes.get(id).map(r=>r.allocated_bytes/r.banks)).v;
  const sample=(name,id,metric)=>stats(forkMeans(records.get([name,state.trimThreads,id].join('-')),metric));
  const trials=group(csv(threshold),r=>r.threads+'-'+r.variant);
  const threads=[9,12,16];
  const thresholdRows=[2,4,6,7].map(n=>{
    const cells=threads.map(t=>{
      const rows=trials.get(t+'-T'+n);
      const value=metric=>stats(forkMeans(rows,metric,4)).v;
      return `<td>${number(value('bytes_op'),1)} Б/оп<small>${number(value('ops_sec')/1e6,2)} млн/с</small></td>`;
    });
    return `<tr><th scope="row">${n} из 8</th>${cells.join('')}</tr>`;
  });
  $('threshold-table').innerHTML=table(['Порог',...threads.map(t=>t+' потоков')],thresholdRows);
  function render(){
    const t=state.trimThreads,metric=state.trimUnit,rate=metric==='ops_sec';
    mark('trim-threads',t);
    mark('trim-unit',metric);
    const rows=[];
    for(const [name,title] of Object.entries(cases)){
      if(name.startsWith('burst')&&t!=='1')continue;
      const data=['32','TRIM','MY'].map(id=>sample(name,id,metric));
      const cells=trialBars(data,x=>rate?number(x/1e6,x<1e6?3:2):fmt(x,'bytes_op',true));
      const [old,now]=data;
      const tone=overlap(old,now)?'':now.v>old.v?'up':'down';
      const gain=rate?`<strong class="${tone}">${compare(now.v,old.v,true)}</strong>`:'';
      rows.push(`<tr data-case="${name}"><th scope="row">${title} ${gain}</th>${cells}</tr>`);
    }
    $('trim-table').innerHTML=table([rate?'млн оп/с ↑':'Б/оп ↓','Без сжатия','Со сжатием','MyMutex'],rows);
    const restored=sample('drained1024','TRIM','ops_sec').v/sample('fresh','TRIM','ops_sec').v;
    const peakCost=id=>stats(forkMeans(records.get('burst1024-1-'+id),'bytes_op')).v;
    const result=rate?`Скорость со сжатием — <strong>${number(100*restored,1)}%</strong> от той же версии без пика.`
      :`При повторных пиках в одном потоке рост таблицы добавляет <strong>${number(peakCost('TRIM')-peakCost('32'),1)} Б/оп</strong>.`;
    $('trim-impact').innerHTML=`После освобождения 1024 ключей вместо 128 блоков (${number(128*bytes('32')/1024,1)} КиБ) остаётся <strong>один (${number(bytes('TRIM'))} Б)</strong>. ${result}`;
    save();
  }
  segments('trim-threads',{'1':'1 поток','8':'8 потоков','16':'16 потоков'},'trimThreads',render);
  segments('trim-unit',trimUnits,'trimUnit',render);
  render();
}
function initSpacing([text,layoutData,checkData]) {
  const steps=['1','4','8','16','32','MY'];
  const sizes=group(csv(layoutData),r=>r.stride);
  const perBlock=new Map(steps.slice(0,-1).map(id=>{
    const records=sizes.get(id);
    if(records?.length!==5||records.some(r=>+r.array_length!==8*id))throw Error('Missing bank measurements');
    return [id,stats(records.map(r=>+r.allocated_bytes/+r.banks)).v];
  }));
  const levelsFor=name=>name==='fresh'?padLevels:['1','8'];
  const index=data=>group(csv(data),r=>[r.scenario,r.threads,r.variant].join('-'));
  const records=index(text),checks=index(checkData);
  const series=new Map();
  for(const name in padCases)for(const t of levelsFor(name)){
    const key=name+'-'+t;
    series.set(key,steps.map(id=>{
      const rows=records.get(key+'-'+id);
      const repeat=checks.get(key+'-'+id);
      const runs=forkMeans(rows,'ops_sec');
      const check=repeat?stats(forkMeans(repeat,'ops_sec')).v:null;
      return {id,runs,check,...stats(runs),bytes:stats(forkMeans(rows,'bytes_op')).v};
    }));
  }
  function layout(step){
    const slots=Array.from({length:8},(_,i)=>`<rect x="${i*step}" width="1" height="16"/>`).join('');
    return `<svg viewBox="0 0 256 16" preserveAspectRatio="none" aria-hidden="true">
      <rect width="${step*8}" height="16" fill="var(--ice)"/><g fill="var(--violet)">${slots}</g>
      <path d="M32 0v16M64 0v16M96 0v16M128 0v16M160 0v16M192 0v16M224 0v16" stroke="#adb7c9" stroke-width=".6"/>
      </svg>`;
  }
  const memory=bytes=>bytes>=2048?number(bytes/1024,2)+' КиБ':number(bytes)+' Б';
  const speed=(key,id)=>series.get(key).find(r=>r.id===id).v;
  const findings=[
    ['fresh','8','Свободные ключи','Шаг 32 вместо 1',speed('fresh-8','32')/speed('fresh-8','1')],
    ['live1024','8','1024 владельца','Шаг 8 вместо 32',speed('live1024-8','8')/speed('live1024-8','32')],
    ['drained1024','1','После пика 1024','Шаг 32 · к скорости без пика',speed('drained1024-1','32')/speed('fresh-1','32')]
  ];
  $('pad-findings').innerHTML=findings.map(([name,t,title,info,ratio])=>
    `<button type="button" data-pad="${name}" data-t="${t}"><span>${title} · ${t==='1'?'1 поток':'8 потоков'}</span>
      <b>${ratio>=1?'+':'−'}${number(Math.abs(ratio-1)*100,1)}%</b>${info}</button>`).join('');
  const rows=[];
  for(const [key,data] of series){
    const [name,t]=key.split('-');
    const base=data.find(r=>r.id==='32');
    const cells=data.map(r=>{
      if(r===base)return `<td><b>${compact(r.v)}</b></td>`;
      const muted=overlap(r,base);
      const cls=muted?'':r.v>base.v?'up':'down';
      return `<td class="${cls}">${compare(r.v,base.v,true)}${muted?'*':''}</td>`;
    });
    rows.push(`<tr data-pad="${name}" data-t="${t}"><th scope="row"><button type="button">${padCases[name]} · ${t}</button></th>${cells.join('')}</tr>`);
  }
  $('pad-grid').innerHTML=table(['Сценарий · потоки',...steps.slice(0,-2).map(s=>'Шаг '+s),'Шаг 32 · оп/с','MyMutex'],rows);
  $('pad-findings').onclick=$('pad-grid').onclick=e=>{
    const row=e.target.closest('[data-pad]');
    if(!row)return;
    state.pad=row.dataset.pad;
    state.threads=row.dataset.t;
    render();
    if(row.tagName==='TR'){
      jump('padding');
      $('pad-case').focus({preventScroll:true});
    }
  };
  function render(){
    const name=state.pad;
    const levels=levelsFor(name);
    if(!levels.includes(state.threads))state.threads=+state.threads<=2?'1':'8';
    const t=state.threads;
    $('pad-case').value=name;
    for(const b of $('pad-threads').children)b.hidden=!levels.includes(b.dataset.value);
    mark('pad-threads',t);
    for(const b of $('pad-findings').children)b.setAttribute('aria-pressed',String(b.dataset.pad===name&&b.dataset.t===t));
    for(const row of $('pad-grid').querySelectorAll('tr[data-pad]')){
      row.classList.toggle('focus-row',row.dataset.pad===name&&row.dataset.t===t);
    }
    const drained=name.startsWith('drained');
    const peak=Number(name.match(/\d+/)?.[0]??(name==='fresh'?0:32));
    const blocks=Math.max(1,peak/8);
    const keys=peak+' '+(peak===256?'ключей':'ключа');
    const setup=drained?`Все ${keys} освободили, в таблице осталось ${blocks} ${blocks===4?'блока':'блоков'}. `
      :peak?`На время замера заняли ${keys}. `:'';
    const action=name==='rotating'?'Потоки перебирают занятые ключи по кругу. Операция — один отказ.'
      :name==='mixed'?'Потоки чередуют отказ и захват своего ключа с освобождением. Считаем их отдельно.'
      :'У каждого потока свой ключ. Захват и освобождение считаем одной операцией.';
    $('pad-mode').textContent=setup+action;
    $('pad-claim').hidden=t!=='16';
    const data=series.get(name+'-'+t);
    const base=data.find(r=>r.id==='32');
    const top=Math.max(...data.slice(0,-1).map(r=>Math.max(r.hi,r.check||0)));
    const reference=data.at(-1);
    const max=reference.lo>2*top?top:Math.max(top,reference.hi);
    const cells=data.map(r=>{
      const my=r.id==='MY';
      const legend=my?'MyMutex':`${r.id}<small>${+r.id*4} Б</small>`;
      const range=compact(r.lo)+' – '+compact(r.hi)+' оп/с';
      const dot=r.check?`<i class="pad-point" style="left:${100*r.check/max}%"></i>`:'';
      const bar=r.hi>max?'<span class="pad-out">Выше шкалы</span>':
        `<span class="r-track" aria-hidden="true"><span class="r-bar" style="width:${100*r.v/max}%"></span>
          <span class="interval" style="left:${100*r.lo/max}%;width:${100*(r.hi-r.lo)/max}%"></span>${dot}</span>`;
      return `<tr data-step="${r.id}" style="--c:${my?algorithms.MY.color:r===base?algorithms.STRIPED.color:'#5382c4'}">
        <th scope="row">${legend}</th><td class="pad-layout">${my?'Связный список':layout(+r.id)}</td>
        <td title="${my?'':blocks+' × '+number(perBlock.get(r.id))+' Б'}">${my?'—':memory(perBlock.get(r.id)*blocks)}</td>
        <td class="pad-rate" title="${range}"><div>${bar}<b>${compact(r.v)}</b></div></td>
        <td>${r===base?'База':compare(r.v,base.v,true)}</td><td>${fmt(r.bytes,'bytes_op',true)}</td></tr>`;
    });
    $('pad-table').innerHTML=table(['STRIDE','Слоты в блоке','Блоки','Оп/с ↑','К шагу 32','Б/оп'],cells);
    const repeat=data.filter(r=>r.check).map(r=>`шаг ${r.id} — ${compact(r.check)}`);
    $('pad-check').hidden=!repeat.length;
    $('pad-check').textContent=repeat.length?'Повтор во всех шести порядках запуска · '+repeat.join(' · ')+' оп/с':'';
    const report=drained?['1','32','MY'].map(id=>{
      const fresh=series.get('fresh-'+t).find(r=>r.id===id);
      const now=data.find(r=>r.id===id);
      return `${id==='MY'?'MyMutex':'шаг '+id} <strong>${number(100*now.v/fresh.v,1)}%</strong>`;
    }):data.slice(0,4).map(r=>{
      const wins=r.runs.filter((speed,i)=>speed>base.runs[i]).length;
      return `шаг ${r.id} <strong>${wins}/6</strong>`;
    });
    $('pad-result').innerHTML=(drained?'Доля от скорости нового мьютекса · ':'Быстрее шага 32 в парных запусках · ')+report.join(' · ');
    save();
  }
  select('pad-case',padCases,'pad',render);
  segments('pad-threads',Object.fromEntries(padLevels.map(i=>[i,i])),'threads',render);
  render();
}
$('sources').innerHTML=[
  ['src/main/kotlin/main.kt#L22-L48','API'],['src/test/kotlin/LincheckRunner.kt','Lincheck Stress и Model Checking'],
  ['src/jmh/kotlin/bench/QueueBench.kt','Очередь'],['src/jmh/kotlin/bench/Workload.kt','Нагрузки JMH'],
  ['src/main/java/CoroutineInternals.java','Сегменты kotlinx.coroutines'],['src/main/kotlin/Requests.kt','Подписки'],
  ['src/test/kotlin/PrimitiveTests.kt','Тесты Linked и Segment'],
  ['src/test/kotlin/BattleTrace.kt','Снимки JVM'],['scripts/battle_results.py','Проверка данных']
].map(([path,title])=>`<a href="${repo+path}">${title} ↗</a>`).join('');

const ready=Promise.all([
  load('battle.csv?v=6').then(initQueue).catch(e=>{console.error(e);fail('Не удалось прочитать замеры очереди.')}),
  load('jmh.csv?v=5').then(initJmh).catch(e=>{console.error(e);fail('Не удалось прочитать результаты JMH.')}),
  load('rejection.csv?v=3').then(initRejections).catch(e=>{console.error(e);fail('Не удалось сравнить версии Striped.')}),
  Promise.all([load('shrink.csv?v=1'),load('shrink_layout.csv?v=1'),load('shrink_threshold.csv?v=1'),load('shrink.json?v=1','json')])
    .then(initShrink).catch(e=>{console.error(e);fail('Не удалось загрузить результаты сжатия.')}),
  Promise.all(['stride','stride_layout','stride_check'].map(name=>load(name+'.csv?v=1')))
    .then(initSpacing).catch(e=>{console.error(e);fail('Не удалось сравнить расстояния между слотами.')})
]);

function renderGrid(alloc){
  $('j-key').textContent=alloc
    ? 'Зелёным отмечен минимум аллокаций в строке.'
    : 'Зелёным отмечено лучшее среднее в строке. Нажмите значение, чтобы увидеть интервал.';
  const rows=Object.entries(cases).map(([test,[title]])=>{
    const groups=ids.map(id=>jmh.get(test+'-'+id));
    const rate=groups[0][0].unit==='ops/s' && !alloc;
    const values=groups.map(g=>g.reduce((sum,r)=>sum+Number(r[alloc?'bytes_op':'value']),0)/g.length);
    const best=rate?Math.max(...values):Math.min(...values);
    const unit=alloc?'Б/оп':rate?'млн/с ↑':'нс/оп ↓';
    const cells=values.map((v,i)=>{
      const zero=alloc && v<.01;
      const text=zero?'≈ 0':number(rate?v/1e6:v,rate?2:alloc?1:2);
      const win=zero||v===best;
      return `<td><button class="${win?'win':''}" data-case="${test}" data-id="${ids[i]}" aria-label="${title} · ${label(ids[i])} · ${text} ${unit}">${text}</button></td>`;
    }).join('');
    return `<tr class="${state.test===test?'focus-row':''}"><th scope="row">${title}</th><td>${unit}</td>${cells}</tr>`;
  });
  $('j-grid').innerHTML=table(['Сценарий','Единицы',...ids.map(label)],rows);
  $('j-grid').onclick=e=>{
    const b=e.target.closest('button');
    if(!b)return;
    $('j-case').value=state.test=b.dataset.case;
    state.jf=b.dataset.id;
    renderJ();
    jump('jmh');
    $('j-rank').querySelector('[aria-pressed=true]').focus({preventScroll:true});
  };
}

function renderCross(){
  const m=state.metric;
  const higher=metrics[m][3];
  const order=['HOT','MASKS','KEYS'];
  const groups=order.map(p=>sorted(series(state.n,state.duration,p),higher));
  const max=Math.max(...groups.flat().map(r=>r.v),1e-8);
  $('profiles-metric').textContent=metrics[m][0]+' · '+durations[state.duration]+' · '+state.n+' корутин';
  const heads=order.map(p=>`<div class="col-title">${profiles[p]}</div>`).join('');
  const grid=ids.map(id=>{
    const row=groups.map((samples,i)=>{
      const r=samples.find(row=>row.id===id);
      const best=r===samples[0], close=best&&overlap(r,samples[1]);
      const value=fmt(r.v,m,true);
      const hint=profiles[order[i]]+' · '+algorithms[id].name+' · '+fmt(r.v,m);
      return `<button type="button" class="cross-cell ${best?'best':''}" title="${hint}" aria-label="${hint}" data-profile="${order[i]}" data-id="${id}" style="--c:${algorithms[id].color}">
        <i style="width:${r.v/max*100}%"></i><span>${value}${close?'*':''}</span></button>`;
    }).join('');
    return `<div class="r-name">${symbol(id)}${label(id)}</div>`+row;
  }).join('');
  $('cross').innerHTML=`<div class="col-title">${higher?'Больше ↑':'Меньше ↓'}</div>${heads}${grid}`;
  $('cross-help').textContent='Рамка — лучшая медиана. * Диапазоны двух лидеров пересекаются.';
  $('cross').onclick=e=>{
    const b=e.target.closest('button');
    if(!b)return;
    state.profile=b.dataset.profile;
    state.focus=b.dataset.id;
    renderQ();jump('results');
    $('rank').querySelector('[aria-pressed=true]').focus({preventScroll:true});
  };
}
