'use strict';

const guide = {
  MY: [
    'CAS добавляет узел в голову списка. Ожидающий подписывается на один конфликт.',
    'Отказ у головы обходится без выделения узла.',
    'Все вставки конкурируют за одну ссылку.'
  ],
  GRAPH: [
    'Слот обозначает запрос, строка битов — его блокирующих предшественников.',
    'Сброс бита обходится без вызова предиката.',
    'Освобождение обходит все готовые строки. Граф занимает до O(n²) бит.'
  ],
  LAZY: [
    'Запрос хранит только ближайший конфликт. При передаче поиск продолжается за ушедшим соседом.',
    'Отмена удаляет подписку за O(1).',
    'Массовый поиск новых конфликтов удерживает монитор.'
  ],
  VERTEX: [
    'Билеты задают порядок в переиспользуемых слотах. Потоки помогают завершить ранние попытки.',
    'Совместимые захваты меняют разные ячейки.',
    'При флаге observed освобождение ищет подписчиков по страницам.'
  ],
  HYBRID: [
    'Позиция в очереди задаёт порядок. У каждой вершины есть список подписчиков.',
    'При передаче пропускает уже проверенные позиции.',
    'Даже совместимые try конкурируют за конец очереди. Позиции одноразовые.'
  ],
  STRIPED: [
    'Для try выделена таблица, для await — очередь с прямыми подписками.',
    'Потоки занимают разные ячейки. Повторный отказ возможен без записи в таблицу.',
    'Если конфликт обнаружен после публикации, 48 Б уже выделены. <a href="#shrink">После сжатия</a> новый пик потребует заново выделить блоки.'
  ],
  LINKED: [
    'Узел запроса входит в кольцо LockFreeLinkedListHead. Поиск идёт от хвоста к голове до первого конфликта.',
    'Отмена исключает узел из списка. Оставшиеся запросы обходят только живых соседей после очистки.',
    'Конкуренты добавляют узлы в один хвост. Если хвост изменился, проверку приходится продолжить.'
  ],
  SEGMENT: [
    'Двусвязный список сегментов kotlinx.coroutines хранит по 32 ссылки. Новый запрос занимает первую нетронутую ячейку хвоста.',
    'Поиск идёт назад по массиву. Полностью выбывший сегмент можно отцепить после продвижения хвоста.',
    'Освобождённая ячейка не используется повторно. Один долгий запрос удерживает целый сегмент.'
  ]
};
function source(id){
  const a=algorithms[id];
  return repo+'src/main/kotlin/'+(a.file||a.name+'.kt');
}
$('cards').innerHTML=ids.map(id=>{
  const a=algorithms[id], [overview,plus,minus]=guide[id];
  return `<article>
    <div class="card-top"><span class="card-key">${symbol(id)}${a.kind}</span><a href="${source(id)}" aria-label="Код ${a.name}">Код ↗</a></div>
    <h3>${a.name}</h3>
    <p>${overview}</p>
    <p class="point">${plus}</p>
    <p class="point limit"><span>${minus}</span></p>
    <button class="show" type="button" data-id="${id}">На схеме ↑</button>
  </article>`;
}).join('');

const stories=[
  ['Две зависимости через соседа',3],
  ['Отмена из середины очереди',3],
  ['Два пробуждения и повторный release',2],
  ['Отложенная проверка соседа',2],
  ['Пересекающиеся ресурсы',4],
  ['Передача между очередью и таблицей',3],
  ['Первый и повторный отказ',2]
];
let snapshots, timer;
function opText([op,id,mask]){
  return mask?`${op} ${id}(${mask})`:`${op} ${id}`;
}
function eventText(frame,prev) {
  const [op,id,mask]=frame.op;
  let text='';
  if(op==='try' && !(id in frame.live)){
    const conflict=Object.keys(frame.live).filter(k=>frame.live[k]&mask);
    text=`Отказ из-за ${conflict.join(', ')}. Очередь не меняется.`;
  } else if(op==='try'||op==='await'){
    const blockers=Object.keys(frame.live).filter(k=>k!==id && (frame.live[k]&mask));
    text=blockers.length?`${id} ждёт завершения ${blockers.join(' и ')}.`:
      `${id} входит сразу.`;
  } else if(!(id in prev.live)){
    text=`${id} уже вышел. Повторный release не затрагивает нового владельца.`;
  } else {
    const resumed=[...prev.waiting].filter(k=>k in frame.live&&!frame.waiting.includes(k));
    text=op==='cancel'?`Запрос ${id} отменён.`:`${id} освобождает ресурсы.`;
    text+=resumed.length?` ${resumed.join(', ')} ${resumed.length===1?'получает':'получают'} доступ.`:' Новых владельцев нет.';
    if(frame.waiting)text+=` ${[...frame.waiting].join(', ')} ${frame.waiting.length===1?'ждёт':'ждут'} дальше.`;
  }
  return text;
}
function graph(frame,id,side) {
  const data=frame[id], keys=Object.keys(frame.live);
  if(!keys.length) return '<div class="graph">Нет активных запросов</div>';
  const depth=k=>1+Math.max(-1,...data.edges.filter(e=>e[0]===k).map(e=>depth(e[1])));
  const maxDepth=Math.max(...keys.map(depth));
  const point={};
  for(let d=0;d<=maxDepth;d++){
    const layer=keys.filter(k=>depth(k)===d);

    layer.forEach((k,i)=>{point[k]={x:240+(i-(layer.length-1)/2)*Math.min(132,434/layer.length),y:32+87*d}});
  }
  const height=64+87*maxDepth;
  const marker='arr-'+side;
  const arrows=data.edges.map(([child,parent])=>{
    const from=point[child],to=point[parent];
    const y0=from.y-23, y1=to.y+26;
    const deferred=data.deferred?.includes(child);
    const mid=(y1+y0)/2;
    return `<path d="M${from.x} ${y0} C${from.x} ${mid} ${to.x} ${mid} ${to.x} ${y1}" stroke="#815229" stroke-width="2.1" fill="none"
      marker-end="url(#${marker})" stroke-dasharray="${deferred?'5 4':'0'}"/>`;
  }).join('');
  const nodes=keys.map(k=>{
    const {x,y}=point[k], wait=frame.waiting.includes(k);
    const color=wait?'#8a4904':'#046147';
    return `<g transform="translate(${x},${y})">
      <rect x="-46" y="-22" width="92" height="44" rx="8" fill="${wait?'#fff1d2':'#d7f6e8'}" stroke="${wait?'#d79f47':'#66bda5'}"/>
      <text fill="${color}" text-anchor="middle" y="-2" font-size="16" font-weight="680">${k}(${frame.live[k]})</text>
      <text fill="${color}" text-anchor="middle" y="14" font-size="12">${wait?'ждёт':'владеет'}</text>
    </g>`;
  }).join('');
  const desc=keys.map(k=>k+'('+frame.live[k]+') '+(frame.waiting.includes(k)?'ждёт '+data.edges.filter(e=>e[0]===k).map(e=>e[1]).join(', '):'владеет')).join('. ');
  return `<div class="graph"><svg viewBox="16 0 448 ${height}" role="img" aria-label="${desc}">
    <defs><marker id="${marker}" markerWidth="7" markerHeight="7" refX="5" refY="3" orient="auto" markerUnits="strokeWidth">
      <path d="M0 0L6 3L0 6Z" fill="#815229"/></marker></defs>${arrows}${nodes}</svg></div>`;
}
function memory(frame,id) {
  const data=frame[id];
  const cls=k=>k==='.'?'free':k==='-'?'retired':frame.waiting.includes(k)?'pending':'own';
  const chip=k=>`<span class="cell ${cls(k)}${k===data.probe?' cached':''}">${k==='.'?'·':k==='-'?'×':k}</span>`;
  const chain=data.chain?`<div class="chain"><code>${id==='MY'?'head':'newest'} → </code>${[...data.chain].map(chip).join('<span class="arrow">⇄</span>')}</div>`:'';
  let content=chain;
  if(id==='LINKED'){
    const ring=['<code>head</code>',...[...data.chain].map(chip),'<code>head</code>'];
    content='<div class="chain">'+ring.join('<span class="arrow">⇄</span>')+'</div>'+
      '<p class="code-note">head.prev → '+(data.chain.at(-1)||'head')+'</p>';
  }
  const row=(name,cells)=>`<div class="memrow"><code>${name}</code>${cells}</div>`;
  const indices=n=>row('индекс',Array.from({length:n},(_,i)=>`<span class="idx">${i}</span>`).join(''));
  if(id==='GRAPH'){
    const slots=data.slots.padEnd(5,'.');
    const bits=nums=>[...slots].map((k,i)=>`<span class="cell ${nums.includes(i)?'bit':'free'}">${Number(nums.includes(i))}</span>`).join('');
    content+=`<div class="memgrid five">${indices(slots.length)}
      ${row('слот',[...slots].map(chip).join(''))}
      ${row('occupied',bits(data.occupied))}
      ${Object.entries(data.rows).map(([v,nums])=>row(v+'.blockers',bits(nums))).join('')}</div>`;
    if(data.deferred)content+=`<p class="code-note">deferred = ${[...data.deferred].join(', ')} · строка отложена</p>`;
    else if(!Object.keys(data.rows).length)content+='<p class="code-note">Готовых строк blockers нет</p>';
  }
  if(data.segment){
    const rows=[0,8,16,24].map(i=>row(i+'–'+(i+7),[...data.segment.slice(i,i+8)].map(chip).join('')));
    content+='<div class="memgrid">'+rows.join('')+'</div>'+
      `<p class="code-note">retired = ${data.start} · published = ${data.end} · × выбыл</p>`;
  }
  if(data.page) {
    const request=frame.op[1];
    const slot=data.checkSlots?.find(i=>i>=0);
    const claim=slot!==undefined&&!(request in frame.live)?row('проверка',[...data.bank].map((k,i)=>
      i===slot?`<span class="cell tentative">${request}</span>`:chip(k)).join('')):'';
    content+=`<div class="memgrid">${indices(8)}${row(data.bank?'await':'страница',[...data.page].map(chip).join(''))}
      ${claim}${data.bank?row('try',[...data.bank].map(chip).join('')):''}</div>`;
    if(data.probe){
      const probe=data.probe.startsWith('scan')?'поиск до свободной ячейки · успехов подряд '+data.probe.at(-1)+'/2':
        `владелец ${data.probe} в try[${data.bank.indexOf(data.probe)}]`;
      content+=`<p class="code-note">probe → ${probe}</p>`;
    }
  }
  if(id==='VERTEX'){
    const tickets=Object.entries(data.tickets).map(([k,n])=>k+' #'+n).join(', ');
    content+=`<p class="code-note">observed = ${data.observed||'∅'} · билеты ${tickets||'∅'}</p>`;
  }
  if(['MY','LAZY','HYBRID','STRIPED','LINKED','SEGMENT'].includes(id)){
    const field=id==='MY'?'dependentHead':id==='LAZY'?'firstWaiter':'children';
    const parents=[...new Set(data.edges.map(e=>e[1]))];
    content+=`<p class="code-note">${parents.length?parents.map(parent=>parent+'.'+field+' → '+data.edges.filter(e=>e[1]===parent).map(e=>e[0]).join(' → ')).join('<br>'):field+' = ∅'}</p>`;
  }
  return content;
}
function explain(frame,id,prev) {
  const data=frame[id];
  const before=prev?.[id]?.edges||[];
  const added=data.edges.filter(e=>!before.includes(e));
  const removed=before.filter(e=>!data.edges.includes(e));
  const edge=e=>e[0]+' → '+e[1];
  const changed=[];
  if(id==='LINKED'){
    const old=prev?.LINKED.chain||'';
    for(const key of old)if(!data.chain.includes(key))changed.push('Узел '+key+' исключён из кольца');
    for(const key of data.chain)if(!old.includes(key))changed.push('Узел '+key+' добавлен перед head');
  }
  if(id==='SEGMENT'){
    [...data.segment].forEach((key,i)=>{
      if(key!=='.'&&key!==prev?.SEGMENT.segment[i])changed.push('slots['+i+'] ← '+(key==='-'?'Retired':key));
    });
  }
  if(removed.length)changed.push('− '+removed.map(edge).join(', '));
  if(added.length)changed.push('+ '+added.map(edge).join(', '));
  if(id==='GRAPH'){
    for(const [key,slots] of Object.entries(data.rows)){
      const previous=prev?.GRAPH.rows[key];
      const cleared=previous?.filter(n=>!slots.includes(n))||[];
      if(cleared.length)changed.push(key+'.blockers · сброс '+cleared.join(', '));
      if(!previous)changed.push(key+'.blockers · номера блокирующих слотов '+slots.join(', '));
    }
  }
  if(id==='VERTEX'&&data.observed!==prev?.VERTEX.observed&&data.observed)changed.push('При выходе '+[...data.observed].join(', ')+' потребуется поиск подписчиков');
  if(id==='STRIPED'&&added.length){
    const fromTable=added.filter(e=>data.bank.includes(e[1]));
    if(fromTable.length)changed.push('Зависимость от владельца в таблице try');
  }
  if(id==='STRIPED'&&data.checkSlots){
    const slot=data.checkSlots.find(i=>i>=0);
    if(!(frame.op[1] in frame.live)){
      changed.push(slot===undefined?'Отказ без публикации заявки.':`При отказе ячейка ${slot} освобождена.`);
    }else if(prev?.STRIPED.probe?.startsWith('scan')){
      changed.push(data.probe?'После публикации нужна повторная проверка на случай смены владельца.':
        'Второй успех подряд отключил предварительный поиск.');
    }
  }
  return changed.join('<br>');
}
function showView(frame,prev,side,masks) {
  const id=state[side], data=frame[id];
  const publication=data.checkSlots?.findIndex(i=>i>=0);
  const checks=data.checks.map(([x,y],i)=>{
    const conflict=masks[x]&masks[y];
    const marker=i===publication?`<span class="published">+ try[${data.checkSlots[i]}]</span>`:'';
    return marker+`<span class="test-pair ${conflict?'hit':''}">${x} ${conflict?'×':'✓'} ${y}</span>`;
  }).join('');
  const delta=explain(frame,id,prev);
  $('view-'+side).innerHTML=`<div class="checks"><b>Проверок · ${data.checks.length}</b> ${checks}</div>
    ${graph(frame,id,side)}
    <div class="storage"><h4>Структура в памяти</h4>${memory(frame,id)}</div>
    ${delta?`<p class="did">${delta}</p>`:''}
    <a class="source" href="${source(id)}">Код ↗</a>`;
}
function stopPlay() {
  clearInterval(timer);timer=null;
  $('play').textContent='▶ Пуск';
}
function showStep() {
  const seq=snapshots[+state.story];
  if(+state.step>=seq.length)state.step=String(seq.length-1);
  const i=+state.step,frame=seq[i],prev=seq[i-1];
  $('story').value=state.story;
  $('left').value=state.left;
  $('right').value=state.right;
  const wasFocused=$('steps').contains(document.activeElement);
  $('steps').innerHTML=seq.map(({op},n)=>`<button type="button" data-step="${n}" aria-pressed="${i===n}"><span>${n+1}</span> ${opText(op)}</button>`).join('');
  const strip=$('steps'), cell=strip.children[i];
  strip.scrollLeft=cell.offsetLeft-strip.offsetLeft-(strip.clientWidth-cell.offsetWidth)/2;
  if(wasFocused) $('steps').children[i].focus({preventScroll:true});
  $('back').disabled=i===0;
  $('next').disabled=i===seq.length-1;
  if($('next').disabled)stopPlay();
  $('event').innerHTML=`<code>${opText(frame.op)}</code><span>${eventText(frame,prev)}</span>`;
  const masks=Object.fromEntries(seq.filter(f=>f.op[2]).map(f=>[f.op[1],f.op[2]]));
  for(const side of ['left','right'])showView(frame,prev,side,masks);
  save();
}
function initStories(data) {
  snapshots=data;
  $('primitive-story').onclick=e=>{
    if(e.ctrlKey||e.metaKey||e.shiftKey||e.altKey)return;
    e.preventDefault();
    stopPlay();
    Object.assign(state,{story:'1',step:'4',left:'LINKED',right:'SEGMENT'});
    showStep();
    jump('structures');
  };
  $('trial-story').onclick=e=>{
    if(e.ctrlKey||e.metaKey||e.shiftKey||e.altKey)return;
    e.preventDefault();
    stopPlay();
    Object.assign(state,{story:'6',step:'2',left:'MY',right:'STRIPED'});
    showStep();
    jump('structures');
  };
  const choices=Object.fromEntries(ids.map(id=>[id,algorithms[id].name]));
  select('story',stories.map(s=>s[0]),'story',()=>{
    stopPlay();state.step=String(stories[state.story][1]);showStep();
  });
  const switchView=side=>{
    const other=side==='left'?'right':'left';
    if(state[other]===state[side])state[other]=ids.find(id=>id!==state[side]);
    showStep();
  };
  select('left',choices,'left',()=>switchView('left'));
  select('right',choices,'right',()=>switchView('right'));
  $('cards').onclick=e=>{
    const button=e.target.closest('button');
    if(!button)return;
    state.right=button.dataset.id;switchView('right');jump('structures');
  };
  function step(n){stopPlay();state.step=String(n);showStep()}
  $('steps').onclick=e=>{const b=e.target.closest('button');if(b)step(b.dataset.step)};
  $('back').onclick=()=>step(+state.step-1);
  $('next').onclick=()=>step(+state.step+1);
  $('play').onclick=()=>{
    if(timer){stopPlay();return}
    if($('next').disabled)step(0);
    $('play').textContent='Ⅱ Пауза';
    timer=setInterval(()=>{state.step=String(+state.step+1);showStep()},2300);
  };
  switchView('left');
}
Promise.all([ready,load('traces.json?v=4','json').then(initStories)]).then(()=>{
  const hash=location.hash.slice(1);
  if(hash && $(hash)) $(hash).scrollIntoView();
}).catch(e=>{console.error(e);fail('Не удалось показать шаги алгоритмов.')});
