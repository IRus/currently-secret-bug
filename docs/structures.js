'use strict';

const guide = {
  MY: [
    'Новые запросы добавляются CAS в голову двусвязного списка. Ожидающий хранит связь с одним предшественником, а у предшественника есть список зависимых запросов.',
    'Если проверенная граница на месте, после неудачной вставки нужно проверить только новые узлы. Конфликт у головы обнаруживается до создания узла.',
    'Все вставки меняют одну голову. Обновление ссылок в двух списках требует дополнительных объектов и атомарных операций.'
  ],
  GRAPH: [
    'Под монитором запрос получает слот. Биты в строке blockers обозначают ранние конфликты. Когда мешает ближайший сосед, построение строки откладывается.',
    'Когда строка уже построена, освобождение сбрасывает бит без нового вызова предиката. Это помогает, когда просыпается сразу много запросов.',
    'При освобождении нужно пройти по всем готовым строкам. Для n запросов может понадобиться до n² бит. Проверки под монитором выполняются по очереди.'
  ],
  LAZY: [
    'Один монитор защищает порядок регистрации и двусвязные списки подписчиков. Запрос запоминает ближайший конфликт. После его ухода поиск продолжается с более старого соседа.',
    'Одна зависимость на ожидающий запрос. Отмена отцепляет его от списка за O(1). Передача посещает непосредственных подписчиков.',
    'Долгая проверка или массовое пробуждение задерживает остальных у монитора. Получившие доступ корутины возобновляются за его пределами.'
  ],
  VERTEX: [
    'Вершины занимают свободные слоты страниц. Билеты упорядочивают ожидающих и конкурирующие попытки. Потоки помогают завершить более ранние конфликты.',
    'Свободные позиции используются повторно. Совместимые попытки могут занимать разные ячейки без общего монитора.',
    'У владельца нет списка подписчиков. Если установлен observed, освобождение ищет их по страницам. Для следующей зависимости нужен новый обход.'
  ],
  HYBRID: [
    'Заявки добавляются в следующую позицию страницы. У вершины есть список children, у ожидающего — ссылка Waiting. Выбывшая позиция остаётся меткой Retired.',
    'Позиция определяет порядок. Ожидающий продолжает поиск перед ушедшим запросом и пропускает уже проверенные позиции.',
    'Даже совместимые try конкурируют за один конец очереди. При проигрыше CAS захват повторяет поиск, а страницы регулярно выделяются заново.'
  ],
  STRIPED: [
    'Для try выделена таблица переиспользуемых ячеек. Для await сохранены страницы с одноразовыми позициями. После публикации try проверяет таблицу и сверяет конец очереди.',
    'Совместимые try могут занимать разные ячейки. Ожидающий продолжает поиск перед предшественником в очереди или после его ячейки в таблице.',
    'Конфликт в таблице может обнаружиться после выделения вершины. Таблица сохраняет пиковую ёмкость, а вызовы await конкурируют за одну позицию.'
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
    <p class="point limit">${minus}</p>
    <button class="show" type="button" data-id="${id}">Показать на схеме ↑</button>
  </article>`;
}).join('');

const stories=[
  ['Две зависимости через соседа',3],
  ['Отмена из середины очереди',3],
  ['Два пробуждения и повторный release',2],
  ['Отложенная проверка соседа',2],
  ['Пересекающиеся ресурсы',4],
  ['Передача между очередью и таблицей',3]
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
    text=`Отказ. ${id} конфликтует с ${conflict.join(', ')} и не регистрируется.`;
  } else if(op==='try'||op==='await'){
    const blockers=Object.keys(frame.live).filter(k=>k!==id && (frame.live[k]&mask));
    text=blockers.length?`${id} ждёт. Среди более ранних запросов ему мешают ${blockers.join(' и ')}.`:
      `${id} получает доступ сразу. Более ранних конфликтов нет.`;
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
  const chip=k=>`<span class="cell ${cls(k)}">${k==='.'?'·':k==='-'?'×':k}</span>`;
  const chain=data.chain?`<div class="chain"><code>${id==='MY'?'head':'newest'} → </code>${[...data.chain].map(chip).join('<span class="arrow">⇄</span>')}</div>`:'';
  let content=chain;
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
  if(data.page) {
    content+=`<div class="memgrid">${indices(8)}${row(data.bank?'await':'страница',[...data.page].map(chip).join(''))}
      ${data.bank?row('try',[...data.bank].map(chip).join('')):''}</div>`;
  }
  if(id==='VERTEX'){
    const tickets=Object.entries(data.tickets).map(([k,n])=>k+' #'+n).join(', ');
    content+=`<p class="code-note">observed = ${data.observed||'∅'} · билеты ожидающих: ${tickets||'∅'}</p>`;
  }
  if(['MY','LAZY','HYBRID','STRIPED'].includes(id)){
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
  if(removed.length)changed.push('Ушли связи '+removed.map(edge).join(', ')+'.');
  if(added.length)changed.push('Появились связи '+added.map(edge).join(', ')+'.');
  const [op,k]=frame.op;
  if(op==='try' && !(k in frame.live)){
    changed.push('Граф сохранён. Неудачный try не занимает места в очереди.');
  } else if(op==='release' && !(k in prev.live)){
    changed.push('Старый Lock больше не владеет позицией.');
  } else if(id==='GRAPH'){
    if(data.deferred?.length)changed.push('Мешает сосед. Остальные конфликты проверятся после его ухода.');
    else if(Object.keys(data.rows).length)changed.push('Строка хранит все найденные конфликты. Единица под номером слота означает ожидание.');
    else changed.push('Занятые позиции отмечены в occupied. Слот можно использовать снова после очистки его столбца.');
  } else if(id==='VERTEX'){
    changed.push(data.observed?'Владельцы с observed могли получить подписчиков. При выходе они просмотрят страницу.':'Освободившаяся ячейка доступна для новой вершины. Порядок ожидания задают билеты.');
  } else if(id==='STRIPED'){
    changed.push(op==='try'?'Владелец входит через переиспользуемую ячейку, очередь остаётся прежней.':
      'Поиск идёт по старым позициям await, затем по ячейкам try от меньших номеров к большим.');
  } else if(id==='HYBRID'){
    changed.push('Порядок задаётся позицией. Метка × закрывает ячейку навсегда, проверенные позиции можно пропустить.');
  } else if(id==='MY'){
    changed.push('Список dependentHead указывает на записи зависимых запросов. При передаче поиск продолжается за ушедшим узлом.');
  } else {
    changed.push('Ожидающие связаны с ближайшим конфликтом. Для передачи достаточно обойти его список firstWaiter.');
  }
  return changed.join(' ');
}
function showView(frame,prev,side,masks) {
  const id=state[side], data=frame[id];
  const checks=data.checks.map(([x,y])=>{
    const conflict=masks[x]&masks[y];
    return `<span class="test-pair ${conflict?'hit':''}">${x} ${conflict?'×':'✓'} ${y}</span>`;
  }).join('');
  $('view-'+side).innerHTML=`<div class="checks"><b>Проверок: ${data.checks.length}</b> ${checks}</div>
    ${graph(frame,id,side)}
    <div class="storage"><h4>Что хранится в памяти</h4>${memory(frame,id)}</div>
    <p class="did">${explain(frame,id,prev)}</p>
    <a class="source" href="${source(id)}">Код ${algorithms[id].name} ↗</a>`;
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
Promise.all([ready,load('traces.json','json').then(initStories)]).then(()=>{
  const hash=location.hash.slice(1);
  if(hash && $(hash)) $(hash).scrollIntoView();
}).catch(e=>{console.error(e);fail('Не удалось показать шаги алгоритмов.')});
