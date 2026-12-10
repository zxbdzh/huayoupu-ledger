const statisticsMetricNames={expense:'支出',income:'收入',balance:'结余'};
const StatisticsPeriod = (() => {
 const types=['week','month','year','custom'];
 const date=(year,month,day)=>new Date(Date.UTC(year,month-1,day));
 const parse=value=>date(...value.split('-').map(Number));
 const key=day=>day.toISOString().slice(0,10);
 const addDays=(day,offset)=>date(day.getUTCFullYear(),day.getUTCMonth()+1,day.getUTCDate()+offset);
 const today=()=>localTime(Date.now()).slice(0,10);
 const earliest='2000-01-01';
 const storageKey='ledger.statistics.v1';
 let type='month', selections={}, trendType='expense';

 function validDate(value){
  return typeof value==='string'&&/^\d{4}-\d{2}-\d{2}$/.test(value)&&value>=earliest&&value<=today()&&key(parse(value))===value;
 }
 function restore(){
  try{
   const saved=JSON.parse(localStorage.getItem(storageKey));
   if(!saved)return;
   for(const kind of ['week','month','year']){
    // 当前周期不保存具体日期，跨周、跨月或跨年后仍指向当前周期。
    if(validDate(saved.selections?.[kind]))selections[kind]=saved.selections[kind];
   }
   const custom=saved.selections?.custom;
   if(Array.isArray(custom)&&custom.length===2&&custom.every(validDate)&&custom[0]<=custom[1])selections.custom=custom;
   if(types.includes(saved.type)&&(saved.type!=='custom'||selections.custom))type=saved.type;
   const metrics=Object.keys(statisticsMetricNames);
   if(metrics.includes(saved.metric))statsType=saved.metric;
   // 旧版没有趋势偏好，首次沿用当时的概览指标；此后分别记住。
   trendType=metrics.includes(saved.trendMetric)?saved.trendMetric:statsType;
  }catch(_){/* 本地存储不可用时仍可浏览统计。 */}
 }
 function save(){
  try{localStorage.setItem(storageKey,JSON.stringify({type,selections,metric:statsType,trendMetric:trendType}))}catch(_){}
 }

 // 用纯日历日期做增减，本地时区只用于确定今天和账单所属日。
 function boundary(kind,anchor,offset=0){
  const year=anchor.getUTCFullYear(),month=anchor.getUTCMonth()+1;
  if(kind==='week')return addDays(anchor,offset*7-(anchor.getUTCDay()+6)%7);
  if(kind==='year')return date(year+offset,1,1);
  return date(year,month+offset,1);
 }
 function range(){
  const now=today(), saved=selections[type];
  if(type==='custom')return {from:saved[0],through:saved[1],monthly:parse(saved[1])-parse(saved[0])>=31*86400000};
  const anchor=parse(saved||now), start=boundary(type,anchor), next=boundary(type,anchor,1);
  const end=key(addDays(next,-1));
  return {from:key(start),through:end<now?end:now,monthly:type==='year'};
 }
 function comparison(current){
  const start=parse(current.from), end=parse(current.through);
  if(type==='custom'){
   const length=Math.round((end-start)/86400000)+1;
   return {current,previous:{from:key(addDays(start,-length)),through:key(addDays(start,-1))},label:'上一时段'};
  }
  const previousStart=boundary(type,start,-1), previousEnd=addDays(start,-1);
  // 只有进行中的自然周期截齐天数，已结束的周期保留各自完整的自然边界。
  if(current.through===today()){
   const days=Math.min(end-start,previousEnd-previousStart)/86400000;
   return {current:{from:current.from,through:key(addDays(start,days))},
    previous:{from:key(previousStart),through:key(addDays(previousStart,days))},label:{week:'上周',month:'上月',year:'上年'}[type]};
  }
  return {current,previous:{from:key(previousStart),through:key(previousEnd)},label:{week:'上周',month:'上月',year:'上年'}[type]};
 }
 function select(kind){
  if(kind==='custom'&&!selections.custom){const {from,through}=range();selections.custom=[from,through]}
  type=kind;
  save();
  drawStats();
 }
 function choose(anchor){
  selections[type]=key(boundary(type,parse(anchor)))===key(boundary(type,parse(today())))?null:anchor;
  save();
  drawStats();
 }
 function move(offset){
  const day=key(boundary(type,parse(selections[type]||today()),offset));
  if(day<=today()&&day>=earliest)choose(day);
 }
 function pick(){
  const {from,through}=range(), max=today();
  const value=selections[type]||max;
  const input=(id,label,value)=>`<label>${label}<input class="month-input" id="${id}" type="date" value="${value}" min="${earliest}" max="${max}" required></label>`;
  const fields=type==='custom'?input('stats-pick-from','开始日期',from)+input('stats-pick-through','结束日期',through):input('stats-pick-date','定位日期',value);
  showSheet('选择统计日期',`<div class="stats-pick-fields">${fields}</div><p id="stats-pick-error" role="status"></p><div class="sheet-actions"><button type="button" id="stats-pick-cancel">取消</button><button type="button" class="primary" id="stats-pick-apply">确定</button></div>`);
  $('stats-pick-cancel').onclick=()=>closeSheet();
  $('stats-pick-apply').onclick=()=>{
   const inputs=Array.from($('sheet-content').querySelectorAll('input'));
   if(inputs.some(field=>!field.checkValidity())||(inputs.length===2&&inputs[0].value>inputs[1].value)){
    $('stats-pick-error').textContent='请选择有效范围，结束日期不能早于开始日期或晚于今天';return;
   }
   if(type==='custom'){selections.custom=inputs.map(field=>field.value);save();drawStats()}
   else choose(inputs[0].value);
   closeSheet();
  };
 }
 function label({from,through}){return from===through?from:`${from} 至 ${through}`}
 function render(window){
  $('stats-month').textContent=label(window);
  $('stats-prev').hidden=$('stats-next').hidden=type==='custom';
  if(type!=='custom'){
   const anchor=parse(selections[type]||today());
   $('stats-prev').disabled=key(boundary(type,anchor,-1))<earliest;
   $('stats-next').disabled=key(boundary(type,anchor,1))>today();
  }
  $('stats-period').querySelectorAll('button').forEach(button=>{
   const active=button.dataset.period===type;
   button.classList.toggle('active',active);
   button.setAttribute('aria-pressed',String(active));
  });
 }
 function buckets(window){
  const first=parse(window.from),last=parse(window.through),result=[];
  for(let day=first;day<=last;){
   const next=window.monthly?boundary('month',day,1):addDays(day,1);
   const end=addDays(next,-1);
   result.push({key:key(day).slice(0,window.monthly?7:10),from:key(day),through:key(end<last?end:last)});
   day=next;
  }
  return result;
 }
 function bind(){
  restore();
  $('stats-type').querySelectorAll('button').forEach(button=>button.onclick=()=>{
   statsType=button.dataset.type;
   save();
   drawStats();
  });
  $('stats-period').querySelectorAll('button').forEach(button=>button.onclick=()=>select(button.dataset.period));
  $('stats-range').onclick=pick;
  $('stats-prev').onclick=()=>move(-1);
  $('stats-next').onclick=()=>move(1);
 }
 function renderTrend(summary,range){
  renderStatisticsTrend(summary,range,trendType);
  $('stats-trend').querySelectorAll('[data-trend-type]').forEach(button=>{
   const active=button.dataset.trendType===trendType;
   button.setAttribute('aria-pressed',String(active));
   // 沿用本次摘要与筛选，只重画趋势，不重新读取或刷新页面其他卡片。
   button.onclick=()=>{
    if(active)return;
    trendType=button.dataset.trendType;
    save();
    renderTrend(summary,range);
   };
  });
 }
 // 助手结果卡“查看明细”：把卡片实际区间设成自定义范围，再重画统计页。
 function setCustom(from,through){
  if(!validDate(from)||!validDate(through)||from>through)return false;
  type='custom';selections.custom=[from,through];save();
  if(typeof page!=='undefined'&&page==='stats')drawStats();
  return true;
 }
 return {range,render,label,buckets,bind,comparison,renderTrend,setCustom};
})();

function statsRecords(range){
 return records.filter(row=>{
  const day=localTime(row.occurredAt).slice(0,10);
  return row.state==='POSTED'&&day>=range.from&&day<=range.through&&
   (!statsReimbursement||!!row.requiresReimbursement===(statsReimbursement==='required'))&&
   (row.direction==='EXPENSE'||row.direction==='INCOME'&&statisticalAmount(row)>0);
 });
}
function readStatistics(range){
 if(native?.statisticsRange){
  const response=JSON.parse(native.statisticsRange(range.from,range.through,range.monthly,statsReimbursement));
  if(!response.ok)throw Error(response.error);
  return response.summary;
 }
 if(native)throw Error('统计读取失败');
 const totals={income:0,expense:0,incomeCount:0,expenseCount:0}, categories=new Map(), subcategories=new Map(), buckets=new Map();

 const rows=statsRecords(range), top=[];
 for(const row of rows){
  const type=row.direction==='INCOME'?'income':'expense', amount=statisticalAmount(row);
  totals[type]+=amount;totals[type+'Count']++;
  const bucket=localTime(row.occurredAt).slice(0,range.monthly?7:10);
  // 排行按一级聚合；完整分类另存一份，点开一级时用来展开二级。
  const parent=String(row.category||'').split('/')[0];
  for(const [groups,value] of [[categories,parent],[buckets,bucket]]){

   const id=JSON.stringify([row.direction,value]);
   const entry=groups.get(id)||{direction:row.direction,name:value,key:value,amount:0,count:0};
   entry.amount+=amount;entry.count++;groups.set(id,entry);
  }
  const subKey=JSON.stringify([row.direction,row.category]);
  const sub=subcategories.get(subKey)||{direction:row.direction,name:row.category,parent,amount:0,count:0};
  sub.amount+=amount;sub.count++;subcategories.set(subKey,sub);

 }
 // 与原生查询保持同序：先按净额倒序，再按时间倒序。
 for(const direction of ['EXPENSE','INCOME']){
  top.push(...rows.filter(row=>row.direction===direction)
   .sort((a,b)=>statisticalAmount(b)-statisticalAmount(a)||b.occurredAt-a.occurredAt)
   .slice(0,6).map(row=>({id:row.id,merchant:row.merchant,category:row.category,note:row.note,
    amount:statisticalAmount(row),occurredAt:row.occurredAt,direction})));
 }
 return {totals,categories:[...categories.values()].sort((a,b)=>b.amount-a.amount),subcategories:[...subcategories.values()].sort((a,b)=>b.amount-a.amount),buckets:[...buckets.values()],top};

}
function statisticsMoney(cents){return `${cents<0?'−':''}¥ ${money(Math.abs(cents||0))}`}
function drawPeriodStats(){
 const range=StatisticsPeriod.range();
 StatisticsPeriod.render(range);
 document.querySelectorAll('#stats-type button').forEach(button=>{
  const active=button.dataset.type===statsType;
  button.classList.toggle('active',active);button.setAttribute('aria-pressed',String(active));
 });
 document.querySelectorAll('#stats-reimbursement button').forEach(button=>button.setAttribute('aria-pressed',String(button.dataset.reimbursement===statsReimbursement)));
 $('stats-reimbursement-value').textContent=statsReimbursement==='required'?'需要报销':statsReimbursement==='notRequired'?'不需要报销':'报销：全部';
 const balance=statsType==='balance';
 const direction=balance?'':statsType==='income'?'INCOME':'EXPENSE';
 const name=statisticsMetricNames[statsType];
 $('analysis-label').textContent=balance?'本期结余':`${name}总计`;
 $('stats-label').textContent=`总${name}`;
 let summary;
 try {summary=readStatistics(range)} catch (_) {summary=null}
 const totals=summary?.totals;
 for(const metric of ['expense','income','balance']){
  $(`stats-${metric}`).textContent=totals?statisticsMoney(statisticsMetric(totals,metric)):'—';
 }
 $('analysis-total').textContent=$(`stats-${statsType}`).textContent;
 $('stats-total').textContent=$('analysis-total').textContent;
 $('stats-count').textContent=totals&&!balance?`共 ${totals[statsType+'Count']} 笔`:'';
 document.querySelector('#stats .stats-chart').hidden=balance||!summary;
 $('stats-ranking-heading').hidden=$('ranking').hidden=balance||!summary;
 drawStatisticsComparison(summary,range);
 if(!balance&&summary)drawStatisticsCategories(summary,range,direction);
 // 结余视图下单笔排行混合收支没有意义，汇总表仍按收支两列展示。
 $('stats-top-heading').hidden=$('stats-top').hidden=balance||!summary;
 $('stats-summary-heading').hidden=$('stats-summary').hidden=!summary;
 if(!balance&&summary)drawStatisticsTop(summary,range,direction);
 if(summary)drawStatisticsSummary(summary,range);
 drawConsumerIndices(summary?.indices);
 StatisticsPeriod.renderTrend(summary,range);
}
/** 刻度分格数：等宽小格比连续细线更像仪表，也更容易看出差距。 */
const INDEX_TICKS=20;
/** 四张卡结构一致：数值、分档标签、分格刻度。不可计算时统一显示「—」。 */
function drawConsumerIndices(indices){
 const root=$('stats-indices');
 if(!root)return;
 // 印章与点评由原生按同一份指数算出，前端只负责摆位置。
 const seal=$('stats-indices-seal'),comment=$('stats-indices-comment');
 seal.textContent=indices?.seal||'';
 seal.hidden=!indices?.seal;
 comment.textContent=indices?.comment||'按本期支出结构估算，四项各自独立，仅供参考。';
 for(const card of root.querySelectorAll('[data-index]')){
  const reading=indices?.[card.dataset.index];
  const available=!!reading&&reading.value!==null;
  const tag=card.querySelector('.index-tag'),bar=card.querySelector('.index-bar');
  card.classList.toggle('index-unavailable',!available);
  card.querySelector('.index-value').textContent=available?reading.text:'—';
  tag.textContent=available?reading.label||'':'';
  tag.hidden=!available||!reading.label;
  // 格子只在首次渲染时建一次，之后切 class，避免每次切月份都重建 DOM。
  if(bar.childElementCount!==INDEX_TICKS)bar.innerHTML='<i></i>'.repeat(INDEX_TICKS);
  const lit=available&&reading.bar!==null?Math.round(reading.bar*INDEX_TICKS):0;
  bar.querySelectorAll('i').forEach((tick,index)=>tick.classList.toggle('lit',index<lit));
 }
}
function drawStatisticsComparison(summary,range){
 const change=$('stats-change'), dates=$('stats-compare-range');
 dates.hidden=true;
 try{
  if(!summary)throw Error();
  const {current,previous,label}=StatisticsPeriod.comparison(range);
  // 对比只用合计，按月汇总可避免长范围生成不需要的逐日数据。
  const prior=readStatistics({...previous,monthly:true}).totals;
  const currentTotals=current.through===range.through?summary.totals:readStatistics({...current,monthly:true}).totals;
  const before=statisticsMetric(prior,statsType), after=statisticsMetric(currentTotals,statsType);
  const count=statsType==='balance'?prior.incomeCount+prior.expenseCount:prior[statsType+'Count'];
  const delta=after-before;
  const difference=delta===0?'金额持平':`较${label}${delta>0?'增加':'减少'} ${before>0&&statsType!=='balance'?`${Math.abs(delta/before*100).toFixed(0)}%`:statisticsMoney(Math.abs(delta))}`;
  change.textContent=count?difference:'上期暂无账单';
  dates.textContent=`${StatisticsPeriod.label(current)} 对比 ${StatisticsPeriod.label(previous)}`;
  dates.hidden=false;
 }catch(_){
  change.innerHTML='统计读取失败 <button type="button" id="stats-retry">重试</button>';
  $('stats-retry').onclick=drawStats;
 }
}
function statisticsMetric(totals,type){return type==='balance'?totals.income-totals.expense:totals[type]}
function drawStatisticsCategories(summary,range,direction){
 // 每次渲染按当前主题选色板，切换外观后不必刷新页面重新加载脚本。
 chartColors=document.documentElement.dataset.theme==='dark'?CHART_COLORS_DARK:CHART_COLORS_LIGHT;
 const ranked=(summary?.categories||[]).filter(row=>row.direction===direction);
 const total=ranked.reduce((sum,row)=>sum+row.amount,0);
 const visible=ranked.length>6?[...ranked.slice(0,5),{name:'其他分类',amount:ranked.slice(5).reduce((sum,row)=>sum+row.amount,0)}]:ranked;
 const percentage=row=>(row.amount/(total||1)*100).toFixed(0);
 let end=0;
 const displayName=row=>categoryLabel(row.name,direction).trim()||'未分类';

 const labels=[];
 $('donut').style.background=total?'conic-gradient('+visible.map((row,i)=>{
  const start=end;
  end+=row.amount/total*100;
  // 太小的扇区只在图例里显示名称，给相邻引线留空间；起点与渐变共用同一角度。
  if(end-start>=3)labels.push({turn:(start+end)/200,color:chartColors[i],name:displayName(row),percent:percentage(row)});
  return `${chartColors[i]} ${start}% ${end}%`;
 }).join(',')+')':'var(--surface-2, #e6edf2)';
 $('donut-labels').innerHTML=statisticsDonutLabels(labels);
 $('chart-labels').innerHTML=visible.map((row,i)=>`<div class="legend-row"><i class="dot" style="background:${chartColors[i]}" aria-hidden="true"></i><span>${escapeText(displayName(row))}</span><span>${percentage(row)}%</span></div>`).join('')||'<span class="muted small">暂无分类数据</span>';
 $('ranking').innerHTML=ranked.map(row=>`<button type="button" data-ranking-category="${escapeText(row.name)}" class="category-row ranking-row">${categoryBadge(row.name,direction)}<span class="category-middle ranking-info"><span class="ranking-line"><span class="category-name">${escapeText(displayName(row))}</span><span class="percentage">${percentage(row)}%</span></span><span class="ranking-scale"><span class="ranking-bar" aria-hidden="true"><i style="width:${percentage(row)}%"></i></span><span class="ranking-meta">${row.count} 笔</span></span></span><span class="category-amount">${statisticsMoney(row.amount)}</span><span class="chevron" aria-hidden="true">›</span></button>`).join('')||'<div class="empty-state">本期暂无这类账单</div>';
 $('ranking').querySelectorAll('[data-ranking-category]').forEach((button,index)=>{
  const row=ranked[index];
  button.onclick=()=>openCategoryBreakdown(summary,row,range,direction);
 });
}
function openCategoryBreakdown(summary,row,range,direction){
 const subs=(summary?.subcategories||[]).filter(item=>item.direction===direction&&item.parent===row.name).sort((a,b)=>b.amount-a.amount);
 // 只有一级本身（未细分）时没有可展开内容，直接进明细。
 const name=categoryLabel(row.name,direction);
 if(subs.length<2){showStatisticsDetails(name,range,direction,row.name,row.count,row.amount);return}
 const label=item=>item.name===item.parent?'未细分':categoryLabel(item.name,direction).split('/').pop();
 showSheet(`${name} · 二级分类`,
  subs.map(item=>`<button class="sheet-row" data-breakdown="${escapeText(item.name)}"><span>${escapeText(label(item))}</span><span>${statisticsMoney(item.amount)} · ${item.count} 笔</span></button>`).join('')+
  `<button class="sheet-row breakdown-all" data-breakdown-all><span>看「${escapeText(name)}」全部账单</span><span>${statisticsMoney(row.amount)}</span></button>`);
 document.querySelectorAll('[data-breakdown]').forEach(button=>{
  const item=subs.find(value=>value.name===button.dataset.breakdown);
  button.onclick=()=>{closeSheet();showStatisticsDetails(categoryLabel(item.name,direction),range,direction,item.name,item.count,item.amount)};
 });
 const all=document.querySelector('[data-breakdown-all]');
 if(all)all.onclick=()=>{closeSheet();showStatisticsDetails(name,range,direction,row.name,row.count,row.amount)};
}

function statisticsDonutLabels(labels){
 const sides=[[],[]];
 for(const label of labels){
  const angle=label.turn*2*Math.PI, x=Math.sin(angle), y=-Math.cos(angle);
  sides[x<0?0:1].push({...label,x,y,target:100+82*y});
 }
 return sides.map((items,side)=>{
  items.sort((a,b)=>a.target-b.target);
  let previous=-12;
  const sign=side?1:-1, elbow=180+sign*92, tip=180+sign*98;
  return items.map(({x,y,target,color,name,percent},index)=>{
   // 保持每侧引线的角度顺序；上下留出两行文字的高度，密集时顺序错开。
   const row=Math.max(previous+28,Math.min(target,184-(items.length-1-index)*28));
   previous=row;
   const shortName=Array.from(name);
   const text=escapeText(shortName.length>6?shortName.slice(0,5).join('')+'…':name);
   const textX=tip+sign*4;
   return `<g><polyline points="${180+72*x},${100+72*y} ${180+90*x},${100+90*y} ${elbow},${row} ${tip},${row}" stroke="${color}"/><circle cx="${tip}" cy="${row}" r="2" fill="${color}"/><text x="${textX}" y="${row-2}" text-anchor="${side?'start':'end'}">${text}<tspan x="${textX}" dy="13"> ${percent}%</tspan></text></g>`;
  }).join('');
 }).join('');
}
function drawStatisticsTop(summary,range,direction){
 const root=$('stats-top'), name=direction==='INCOME'?'收入':'支出';
 const rows=(summary?.top||[]).filter(row=>row.direction===direction);
 if(!rows.length){root.innerHTML=`<p class="empty-state">本期暂无${name}账单</p>`;return}
 root.innerHTML=rows.map((row,index)=>{
  const category=String(row.category||'').trim()||'未分类';
  // 副标题优先商户，其次备注，都没有时退回发生日期，避免出现空行。
  const detail=String(row.merchant||'').trim()||String(row.note||'').trim()||localTime(row.occurredAt).slice(5,10).replace('-','.');
  return `<button type="button" class="stats-top-row" data-top-record="${row.id}"><span class="stats-top-rank" aria-hidden="true">${index+1}</span>${categoryBadge(category,row.direction)}<span class="stats-top-info"><span class="category-name">${escapeText(categoryLabel(category,row.direction))}</span><small>${escapeText(detail)}</small></span><span class="category-amount">${statisticsMoney(row.amount)}</span><span class="chevron" aria-hidden="true">›</span></button>`;

 }).join('');
 root.querySelectorAll('[data-top-record]').forEach(button=>{
  button.onclick=()=>{
   const anchor=button.getBoundingClientRect();
   // 打开失败时保持原列表，不做额外跳转。
   if(!openRecord(Number(button.dataset.topRecord),false,anchor,()=>drawStats()))button.focus({preventScroll:true});
  };
 });
}
function drawStatisticsSummary(summary,range){
 const root=$('stats-summary');
 const rows=new Map();
 for(const entry of summary?.buckets||[]){
  const cell=rows.get(entry.key)||{expense:0,income:0};
  if(entry.direction==='INCOME')cell.income+=entry.amount;else cell.expense+=entry.amount;
  rows.set(entry.key,cell);
 }
 // 用完整桶列表补齐没有账单的区间，统计范围里的空缺也要显示为 0。
 const buckets=StatisticsPeriod.buckets(range).map(bucket=>({...bucket,...(rows.get(bucket.key)||{expense:0,income:0})}));
 const totals={expense:summary?.totals?.expense||0,income:summary?.totals?.income||0};
 // 均值按区间总天数（或总月数）平摊，和账单汇总的日期范围对齐；有账单的天数会让稀疏数据显得虚高。
 const average={expense:Math.round(totals.expense/buckets.length),income:Math.round(totals.income/buckets.length)};
 const balance=cell=>cell.income-cell.expense;
 const money=cell=>cell>0?`+${statisticsMoney(cell)}`:statisticsMoney(cell);
 const label=bucket=>range.monthly?`${Number(bucket.key.slice(5))}月`:`${Number(bucket.key.slice(5,7))}.${Number(bucket.key.slice(8))}`;
 const line=(name,cells,className='')=>`<tr${className?` class="${className}"`:''}><th scope="row">${name}</th><td>${statisticsMoney(cells.expense)}</td><td>${statisticsMoney(cells.income)}</td><td class="${balance(cells)<0?'negative':''}">${money(balance(cells))}</td></tr>`;
 root.innerHTML=`<table class="stats-summary-table"><thead><tr><th scope="col">日期</th><th scope="col">支出</th><th scope="col">收入</th><th scope="col">结余</th></tr></thead><tbody>${line('总计',totals,'summary-total')}${line(range.monthly?'月均':'日均',average,'summary-average')}${buckets.map(bucket=>line(label(bucket),bucket)).join('')}</tbody></table>`;
}
function renderStatisticsTrend(summary,range,metric){
 const root=$('stats-trend-content'),name=statisticsMetricNames[metric];
 const direction=metric==='balance'?'':metric.toUpperCase();
 $('stats-trend-title').textContent=`${name}趋势`;
 const entries=(summary?.buckets||[]).filter(bucket=>!direction||bucket.direction===direction);
 if(!entries.length){root.innerHTML=`<p class="empty-state">${summary?'暂无趋势数据':'趋势暂不可用'}</p>`;return}
 const lookup=new Map();
 for(const entry of entries){
  const point=lookup.get(entry.key)||{amount:0,count:0};
  point.amount+=(entry.direction==='EXPENSE'&&!direction?-1:1)*entry.amount;
  point.count+=entry.count;
  lookup.set(entry.key,point);
 }
 const buckets=StatisticsPeriod.buckets(range).map(bucket=>({...bucket,amount:0,count:0,...lookup.get(bucket.key)}));
 const positive=buckets.reduce((max,bucket)=>Math.max(max,bucket.amount),0);
 const negative=buckets.reduce((max,bucket)=>Math.max(max,-bucket.amount),0);
 const span=positive+negative||1,zero=negative/span*100;
 // 轴标签按约 6 个刻度稀疏显示，首尾必显，避免窄屏挤成一片。
 const step=Math.max(1,Math.ceil(buckets.length/6));
 const first=Math.max(0,buckets.findIndex(bucket=>bucket.amount));
 root.innerHTML=`<button type="button" class="stats-trend-picked" id="stats-trend-picked"></button><div class="stats-trend-points">${buckets.map((bucket,index)=>{
  // 用同一标尺绘制正负值，零线随两个方向的最大金额移动。
  const bottom=(negative+Math.min(bucket.amount,0))/span*100;
  const amount=statisticsMoney(bucket.amount),date=StatisticsPeriod.label(bucket);
  const text=range.monthly?`${Number(bucket.key.slice(5))}月`:`${Number(bucket.key.slice(8))}日`;
  const show=index===0||index===buckets.length-1||index%step===0;
  return `<button type="button" class="stats-trend-point" data-bucket="${bucket.key}" aria-label="${date} ${amount}" title="${amount}"><span class="stats-plot"><i class="${bucket.amount<0?'negative':''}" style="--size:${Math.abs(bucket.amount)/span*100}%;--bottom:${bottom}%" aria-hidden="true"></i></span><span class="stats-trend-label">${show?text:''}</span></button>`;
 }).join('')}</div><details class="stats-trend-values"><summary>查看趋势数值</summary><table><thead><tr><th scope="col">日期</th><th scope="col">${name}</th></tr></thead><tbody>${buckets.map(bucket=>`<tr><td>${StatisticsPeriod.label(bucket)}</td><td>${statisticsMoney(bucket.amount)}</td></tr>`).join('')}</tbody></table></details>`;
 const picked=$('stats-trend-picked');
 // 零线高度按绘图区 112px 换算成像素，交给滚动容器统一绘制，避免柱间断口。
 root.querySelector('.stats-trend-points').style.setProperty('--zero-px',`${112*zero/100}px`);
 const select=(index)=>{
  const bucket=buckets[index];
  picked.innerHTML=`<span>${StatisticsPeriod.label(bucket)}</span><b>${name} ${statisticsMoney(bucket.amount)}</b><i aria-hidden="true">›</i>`;
  picked.onclick=()=>showStatisticsDetails(`${name}明细`,bucket,direction,null,bucket.count,bucket.amount);
  root.querySelectorAll('.stats-trend-point').forEach((button,position)=>button.classList.toggle('picked',position===index));
 };
 select(first);
 root.querySelectorAll('[data-bucket]').forEach((button,index)=>{
  const bucket=buckets[index];
  button.onclick=()=>{
   select(index);
   showStatisticsDetails(`${name}明细`,bucket,direction,null,bucket.count,bucket.amount);
  };
 });
}
function showStatisticsDetails(title,range,direction,category,count,amount,loadPage){
 const reimbursement=statsReimbursement;
 const groups=(direction?[direction]:['INCOME','EXPENSE']).map(direction=>({direction,rows:[],cursor:null,more:true,failed:false}));
 function load(group){
  try{
   let currentTotal=null;
   if(native || loadPage){
    const {occurredAt=0,id=0}=group.cursor||{};
    const selected=JSON.stringify(category===null?[]:[category]);
    // 助手报告提供原始筛选查询，直达与金额统计一致的记录。
    const result=JSON.parse(loadPage ? loadPage(occurredAt,id) :
      native.statisticsRangeRecords(range.from,range.through,group.direction,selected,occurredAt,id,reimbursement));
    if(!result.ok)throw Error();
    group.rows.push(...result.records);
    group.cursor=result.nextCursor;group.more=result.hasMore;
    if(loadPage&&Number.isFinite(result.amount)&&Number.isFinite(result.count))currentTotal={amount:result.amount,count:result.count};
   }else{
    group.rows=statsRecords(range).filter(row=>(category===null||row.category===category||String(row.category).startsWith(category+'/'))&&row.direction===group.direction)

     .sort((a,b)=>b.occurredAt-a.occurredAt||b.id-a.id);
    group.more=false;
   }
   group.failed=false;
   if(currentTotal){count=currentTotal.count;amount=currentTotal.amount;}
  }catch(_){group.failed=true}
 }
 function render(top=0){
  const sections=groups.map((group,index)=>{
   const rows=group.rows.map(row=>`<button type="button" class="category-detail-row" data-category-record="${row.id}">${ledgerIcon(row)}<span><b>${escapeText(row.merchant||'待补全商户')}</b><small>${localTime(row.occurredAt).replace('T',' ')}</small></span><strong>${signedMoney(statisticalAmount(row),row.direction==='INCOME')}</strong><span class="chevron" aria-hidden="true">›</span></button>`).join('');
   const name=group.direction==='INCOME'?'收入':'支出';
   const more=group.more?`<button type="button" ${groups.length===1?'id="category-more"':''} data-stats-more="${index}" class="load-more-records">${group.failed?'明细读取失败，重试':'加载更多'}</button>`:'';
   return `<section class="stats-detail-section">${groups.length>1?`<h3>${name}</h3>`:''}<div class="category-detail-list">${rows||(group.failed?'':'<p class="empty-state">暂无账单</p>')}</div>${more}</section>`;
  }).join('');
  showSheet(title,`<p class="sheet-copy">${StatisticsPeriod.label(range)} · ${count} 笔 · ${statisticsMoney(amount)}</p>${sections}`);
  const content=$('sheet-content');content.scrollTop=top;
  content.querySelectorAll('[data-category-record]').forEach(button=>button.onclick=()=>{
   const anchor=button.getBoundingClientRect(), previousTop=content.scrollTop, id=Number(button.dataset.categoryRecord);
   closeSheet(false);
   const reopen=()=>{
    render(previousTop);
    content.querySelector(`[data-category-record="${id}"]`)?.focus({preventScroll:true});
   };
   if(!openRecord(id,false,anchor,reopen))reopen();
  });
  content.querySelectorAll('[data-stats-more]').forEach(button=>button.onclick=()=>{
   const scrollTop=content.scrollTop;load(groups[Number(button.dataset.statsMore)]);render(scrollTop);
  });
 }
 groups.forEach(load);
 render();
}
