'use strict';
const $=id=>document.getElementById(id);
const native=window.LedgerNative;
// Android 11 may ship an older WebView that supports grid gap but not flex gap.
const gapProbe=document.createElement('div');gapProbe.style.cssText='display:flex;flex-direction:column;row-gap:1px;position:absolute;visibility:hidden';gapProbe.innerHTML='<div style="height:1px"></div><div style="height:1px"></div>';document.body.append(gapProbe);document.body.classList.toggle('no-flex-gap',gapProbe.scrollHeight!==3);gapProbe.remove();
let query='',searching=false;
let ledgerView=null,viewKey='',viewLimit=200,searchTimer,undoTimer;
let dataRevision='',loadedScope='',loadingPage=false,editorBaseline=null,recordReturnControl=null;
const listScope=()=>JSON.stringify([month,query,filter]);
let recognitionTasks=[],recordPanelOpen=false,recordPanelClosing=false,recordAnchor=null,recordHome=null,recordReturnAction=null;
let ledgerTouchActive=false,ledgerRenderPending=false;
let lastControl=null,lastControlAt=0,sheetAnchor=null,sheetClosing=false,manualOpen=false,manualClosing=false,manualHome=null,manualAnchor=null,manualReturnControl=null;
function controlBounds(control){if(!control?.getBoundingClientRect)return null;const r=control.getBoundingClientRect();return {left:r.left,top:r.top,width:r.width,height:r.height,radius:parseFloat(getComputedStyle(control).borderTopLeftRadius)||Math.min(r.width,r.height)/2}}
function clickOrigin(){return Date.now()-lastControlAt<1200?controlBounds(lastControl):null}
function nativeOrigin(control){const r=controlBounds(control);if(!r)return '{}';const left=Math.max(0,r.left),top=Math.max(0,r.top),width=Math.max(0,Math.min(innerWidth,r.left+r.width)-left),height=Math.max(0,Math.min(innerHeight,r.top+r.height)-top);return JSON.stringify({left,top,width,height,radius:Math.min(r.radius,width/2,height/2),viewportWidth:innerWidth})}
document.addEventListener('click',e=>{const control=e.target.closest('button,[role="button"]');if(control){lastControl=control;lastControlAt=Date.now()}},true);
let automatic={enabled:false,applications:[]},screenshotStorage={},captureHealth={enabled:false,ready:false},visionAi={},visionFormLoaded=false,merchantProfiles=[],cloudBackup={};
let records=[],streak=null,channels={},accounts=[],bankOptions=[],customCategories={expense:[],income:[]},categoryTree={expense:[],income:[]},categoryNames={expense:{},income:{}},categoryIcons={expense:{},income:{}},categoryIconChoices=[],categoryMigrationNotified=false,automationRunning=false,filter='expense',page='ledger',month=localMonth(Date.now()),draft=null,working=false,importAi=false,importError='',previewUrl='',timer;
// 周期记账补出来的账来源是 MANUAL，靠 origin 单独标出来，否则会被读成手工记的。
const captureName=r=>r.origin==='周期记账'?'周期':(r.captureMode==='page'||['page_auto','wechat_auto','payment_auto'].some(origin=>String(r.origin||'').startsWith(origin))||/^(page_auto|wechat_auto|payment_auto)/.test(String(r.diagnostic?.trigger||''))?'自动记账':sourceNames[r.source]);
const sourceNames={OCR:'摇一摇',IMAGE:'图片导入',SMS:'自动 · 短信',NOTIFICATION:'自动 · 通知',MANUAL:'手动'};
// 分类树由 Native 下发；这里只保留图标别名，用于旧账单和自定义分类推断图标。
const amountFormatter=new Intl.NumberFormat('en-US',{minimumFractionDigits:0,maximumFractionDigits:2});
const money=cents=>amountFormatter.format(Number(cents||0)/100);
const amountPrefix=income=>`${income?'+':'−'} ¥`;
const signedMoney=(cents,income=false)=>`${amountPrefix(income)} ${money(cents)}`;
function escapeText(value){const e=document.createElement('span');e.textContent=value??'';return e.innerHTML.replace(/"/g,'&quot;').replace(/'/g,'&#39;')}
function localTime(time){const d=new Date(time),pad=n=>String(n).padStart(2,'0');return `${d.getFullYear()}-${pad(d.getMonth()+1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`}
function localMonth(time){const d=new Date(time),value=`${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}`;return value.length<7?localTime(time).slice(0,7):value.slice(0,7)}
function monthRecords(){return records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month)}
function statisticalAmount(r){return Number(r.statisticalAmountCents??r.amountCents??0)}
function sums(list){return list.reduce((a,r)=>{a[r.direction==='INCOME'?'income':'expense']+=statisticalAmount(r);return a},{income:0,expense:0})}
function notify(text){const t=document.querySelector('.toast');t.textContent=text;t.classList.add('show');clearTimeout(timer);timer=setTimeout(()=>t.classList.remove('show'),2600)}
function showUndo(deletion){let bar=$('delete-undo');clearTimeout(undoTimer);if(!deletion||deletion.expiresAt<=Date.now()){bar?.remove();return}if(!bar){bar=document.createElement('div');bar.id='delete-undo';bar.className='delete-undo';bar.setAttribute('role','status');document.body.append(bar)}bar.innerHTML='<span>已删除</span><button type="button">撤销</button>';bar.querySelector('button').onclick=()=>{try{const result=JSON.parse(native.undoDelete(deletion.id));if(!result.ok){notify(result.error||'撤销时间已过');bar.remove();return}bar.remove();viewKey='';refresh();if(page==='stats')drawStats();notify('已恢复账单')}catch(_){notify('恢复失败，请重试')}};undoTimer=setTimeout(()=>bar.remove(),deletion.expiresAt-Date.now())}
function loadedTotals(){return ledgerView?.summary?.totals||sums(monthRecords())}
function loadedCategories(type){return ledgerView?.summary?.categories?.filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE'))||categoryTotals(monthRecords().filter(r=>r.direction===(type==='income'?'INCOME':'EXPENSE')))}
function remember(){try{native?.remember(JSON.stringify(getState()))}catch(_){}}
function getState(){return {page,recordPanel:recordPanelOpen,manualPanel:manualOpen,accountDetail:AccountExperience.state(),manualSelection:RecordExperience.state(),month,filter,billReport:BillReportUI.state(),editorBaseline,draft:draft?{...draft,...readDraft()}:null,previewUrl,manual:{amount:$('manual-amount').value,note:$('manual-note').value,type:manualType,category:manualCategory},statsReimbursement,assetsHidden}}
function go(id){closeSheet(false);$('stats-reimbursement').open=false;if(manualOpen||manualClosing)closeManual(false);if(recordPanelOpen||recordPanelClosing)closeRecordPanel(false);if(id!=='ledger'&&searching)setSearchOpen(false,false);page=id;document.querySelectorAll('.screen').forEach(s=>s.classList.toggle('mobile-active',s.id===id));if(id==='ledger')MonthlyBudget.open();if(id==='import'&&!draft)newDraft();if(id==='manual'){drawCategories();RecordExperience.manualFields()}if(id==='stats')drawStats();if(typeof AssistantScreen!=='undefined'&&id!=='assistant')AssistantScreen.close();if(id==='assistant')AssistantScreen.open();if(id==='assets')drawAssets();if(id==='account-detail')AccountExperience.renderDetail();if(id==='recurring')RecurringUI.render();if(id==='vision-ai')drawVisionAi();if(id==='merchant-profiles')drawMerchantProfiles();remember()}
function categoryStyle(r){return [iconForCategory(r.category,r.direction),r.direction==='INCOME'?'pink':/交通|停车|高速/.test(r.category)?'blue':/购物|服饰|日用/.test(r.category)?'orange':'green']}
function ledgerIcon(r,pending=false){
 // 设过图标的分类优先于通用标识，商户图片仍由下方逻辑优先展示。
 const customized=customCategoryIcon(r.category,r.direction);
 const wechat=!customized&&r.paymentProvider==='wechat'&&['','其他','其他收入'].includes(String(r.category||'').trim());
 const [icon,color]=wechat?['weixin','green']:pending&&!customized?['wand-magic-sparkles','blue']:categoryStyle(r);
 const fallback=icon?`<i class="${wechat?'fa-brands':'fa-solid'} fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(r.category||'其他')[0])}</span>`;
 if(!r.hasMerchantIcon||!/^[a-f0-9]{64}$/.test(r.merchantIconKey||''))return `<span class="category-icon ${color}">${fallback}</span>`;
 return `<span class="category-icon ${color} merchant-icon"><img src="https://appassets.androidplatform.net/merchant-icon/${r.merchantIconKey}.img?v=${r.merchantIconRevision||0}" alt="" decoding="async"/>${fallback}</span>`;
}

function render(){
 const list=monthRecords(),total=loadedTotals(),[y,m]=month.split('-');
 document.querySelector('#month h1').textContent=`${y}年${Number(m)}月`;
 const selected=filter==='income'?'income':'expense',direction=selected==='income'?'INCOME':'EXPENSE';
 document.querySelector('.balance-title').textContent=selected==='income'?'本月收入':'本月支出';
 document.querySelector('.balance-number').innerHTML=`<small>¥</small> ${money(total[selected])}`;
 // 连续记账不分收支，跟着首屏的笔数一起展示；没有连续时不占位。
 const streakNote=streak&&streak.current>0?` · 连续 ${streak.current} 天`:'';
 $('home-count').textContent=`共 ${total[selected+'Count']??list.filter(r=>r.direction===direction).length} 笔${selected==='income'?'收入':'消费'}${streakNote}`;
 document.querySelector('.totals').innerHTML=`<div>收入 ¥ ${money(total.income)}</div><div>支出 ¥ ${money(total.expense)}</div>`;
 drawChart(list,new Date(),ledgerView?.summary?.days);
 const previous=localMonth(new Date(Number(y),Number(m)-2,1).getTime()),before=ledgerView?.summary?.previous?.[selected]??sums(records.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===previous))[selected];
 $('home-change').textContent=before?`较上月 ${total[selected]>=before?'↑':'↓'} ${Math.abs((total[selected]-before)/before*100).toFixed(0)}%`:'本月每日趋势';
 MonthlyBudget.render(total.expense,selected==='income',month);
 const search=query.toLowerCase();
 const shown=records.filter(r=>(r.state==='POSTED'||r.state==='REVIEW')&&(query||localMonth(r.occurredAt)===month)
  &&(filter==='income'?r.direction==='INCOME':r.direction!=='INCOME')
  &&(!query||[r.merchant,r.category,categoryLabel(r.category,r.direction),r.note,r.transactionId,sourceNames[r.source]].some(v=>String(v||'').toLowerCase().includes(search))));
 const attempts=recognitionTasks.filter(t=>!t.recordId&&!['SKIPPED','DUPLICATE'].includes(t.status)&&localMonth(t.createdAt)===month&&(!query||[captureName(t),taskNames[t.status],t.message].some(v=>String(v||'').toLowerCase().includes(search))));
 const timeline=[...shown.map(record=>({record,time:record.occurredAt,id:record.id})),...attempts.map(task=>({task,time:task.createdAt,id:task.id}))].sort((a,b)=>b.time-a.time||b.id-a.id||Number(!!a.task)-Number(!!b.task));
 const groups=new Map();for(const item of timeline){const key=localTime(item.time).slice(0,10);if(!groups.has(key))groups.set(key,[]);groups.get(key).push(item)}
 const dailyTotals=new Map();if(!query&&ledgerView?.summary?.days)for(const row of ledgerView.summary.days)if(row.direction===direction)dailyTotals.set(row.day,(dailyTotals.get(row.day)||0)+row.amount);
 const today=localTime(Date.now()).slice(0,10),yesterday=localTime(Date.now()-86400000).slice(0,10);
 const timelineMarkup=[...groups].map(([key,items])=>{
  const rows=items.filter(item=>item.record).map(item=>item.record),d=new Date(items[0].time);
  const label=key===today?'今天':key===yesterday?'昨天':['星期日','星期一','星期二','星期三','星期四','星期五','星期六'][d.getDay()];
  const pending=rows.filter(r=>r.state==='REVIEW').length,dayTotal=!query&&ledgerView?.summary?.days?(dailyTotals.get(d.getDate())||0):sums(rows.filter(r=>r.state==='POSTED'))[selected];
  return `<div class="date-line day-header"><span>${d.getMonth()+1}月${d.getDate()}日　${label}</span><span>${pending?pending+' 笔待确认':rows.some(r=>r.state==='POSTED')?'¥ '+money(dayTotal):'识别记录'}</span></div><section class="card transactions">`+items.map(item=>{
   if(item.task)return recognitionRow(item.task);
   const r=item.record,category=categoryLabel(r.category||'其他',r.direction);
   const pending=r.state==='REVIEW',income=r.direction==='INCOME',source=captureName(r)||'手动',aiSource=['OCR','IMAGE'].includes(r.source);
   return swipeRow(`<button class="transaction entry ${pending?'ai-pending-entry':''}" ${pending?'data-pending':'data-record'}="${r.id}" aria-label="${pending?'':'编辑'}${escapeText(r.merchant||'待补全商户')}，${pending?'待确认记账':(income?'收入':'支出')+money(r.amountCents)+'元'}，${escapeText(category)}，${escapeText(source)}">${ledgerIcon(r,pending)}<span class="record-main entry-text"><span class="record-name entry-title">${escapeText(r.merchant||'待补全商户')}</span><span class="record-meta entry-subtitle"><span class="record-time">${localTime(r.occurredAt).slice(11)}</span><span class="record-category">${escapeText(category)}</span>${BillLabels.badge(r)}${r.isReimbursementRepayment?`<span class="tag reimbursement-received">含报销到账 ¥${money(r.reimbursementReceivedCents)}</span>`:""}<span class="tag ${aiSource?'ai':r.source==='MANUAL'?'manual':''}">${escapeText(source)}</span></span></span>${pending?'<span class="pending tag">待确认</span>':`<span class="amount entry-amount ${income?'positive':''}">${signedMoney(r.amountCents,income)}</span>`}<span class="chevron" aria-hidden="true">›</span></button>`,r.id,false,r.merchant||'账单');
  }).join('')+'</section>';
 }).join('');
 renderTimeline((query?'<p class="search-scope">搜索全部月份</p>':'')+(timelineMarkup||`<div class="empty-state">${query?'未找到匹配的账单':'这个月还没有'+(selected==='income'?'收入':'支出')+'账单'}<br>点击底部 + 手动记账或导入账单截图</div>`)+(ledgerView?.hasMore?'<button type="button" id="load-more-records" class="load-more-records">加载更多账单</button>':''));
 if($('load-more-records'))$('load-more-records').onclick=loadMoreRecords;
 $('entries').querySelectorAll('.merchant-icon img').forEach(img=>{const failed=()=>{img.parentElement.classList.remove('merchant-icon');img.remove()};img.onerror=failed;if(img.complete&&!img.naturalWidth)failed()});
 $('entries').querySelectorAll('[data-record],[data-pending]').forEach(e=>e.onclick=()=>openRecord(Number(e.dataset.record||e.dataset.pending),false,e.getBoundingClientRect()));
 $('entries').querySelectorAll('[data-task]').forEach(e=>e.onclick=()=>openTask(Number(e.dataset.task),e.getBoundingClientRect()));
 bindSwipeRows();
 document.querySelectorAll('[data-filter]').forEach(e=>{e.classList.toggle('active',e.dataset.filter===filter);e.setAttribute('aria-pressed',String(e.dataset.filter===filter))});
 drawSettings();
}
// Keep unchanged rows alive across native snapshot updates. Replacing a button
// between touch-down and touch-up cancels its click in Android WebView.
function renderTimeline(markup){
 if(ledgerTouchActive){ledgerRenderPending=true;return}
 if($('entries')._timelineMarkup===markup)return;
 const existing=new Map(Array.from($('entries').querySelectorAll('.swipe-row')).map(row=>[row.dataset.swipeKey,row]));
 const template=document.createElement('template');template.innerHTML=markup;
 template.content.querySelectorAll('.swipe-row').forEach(row=>{const previous=existing.get(row.dataset.swipeKey),html=row.outerHTML;if(previous&&previous._timelineMarkup===html)row.replaceWith(previous);else row._timelineMarkup=html});
 // Avoid detaching the touch target at all when the timeline has not changed.
 $('entries').textContent='';$('entries').appendChild(template.content);$('entries')._timelineMarkup=markup;
}
const taskNames={QUEUED:'等待识别',CAPTURING:'正在截图',RECOGNIZING:'AI 识别中',FAILED:'识别失败',NO_BILL:'未识别到账单',DUPLICATE:'已跳过重复',CANCELLED:'已停止',REVIEW:'待确认',SUCCEEDED:'已记账'};
function recognitionRow(t){const running=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status),label=taskNames[t.status]||'识别记录';return swipeRow(`<button class="entry recognition-entry ${running?'is-recognizing':'is-failed'}" data-task="${t.id}" aria-label="${escapeText(captureName(t)||'图片识别')}，${label}"><span class="category-icon">${running?'<span class="recognition-spinner" aria-hidden="true"></span>':'<i class="fa-regular fa-image" aria-hidden="true"></i>'}</span><span class="entry-text"><span class="entry-title">${label}</span><span class="entry-subtitle">${localTime(t.createdAt).slice(11)} · ${escapeText(captureName(t)||'图片识别')}</span></span><span class="recognition-state">${running?'处理中':'未入账'}</span><span class="chevron" aria-hidden="true">›</span></button>`,t.id,true,'识别记录',running)}
function swipeRow(content,id,task,label,busy=false){return `<div class="swipe-row" data-swipe-key="${task?'task':'record'}:${id}"><button class="swipe-delete" type="button" tabindex="-1" aria-hidden="true" aria-label="删除${escapeText(label)}" data-delete-id="${id}" data-delete-task="${task}" ${busy?'disabled':''}><i class="fa-regular fa-trash-can" aria-hidden="true"></i><span>${busy?'识别中':'删除'}</span></button>${content}</div>`}
function setSwipeOpen(row,open){row.classList.toggle('swipe-open',open);row.classList.remove('swipe-dragging');row.querySelector('.swipe-delete').tabIndex=open?0:-1;row.querySelector('.swipe-delete').setAttribute('aria-hidden',String(!open));row.querySelector('.entry').style.removeProperty('transform')}
function closeSwipeRows(except=null){$('entries').querySelectorAll('.swipe-open').forEach(row=>{if(row!==except)setSwipeOpen(row,false)})}
function bindSwipeRows(){
 $('entries').querySelectorAll('.swipe-row').forEach(row=>{
  if(row._swipeBound)return;row._swipeBound=true;
  const entry=row.querySelector('.entry'),remove=row.querySelector('.swipe-delete');let gesture=null,suppressUntil=0;
  entry.addEventListener('pointerdown',e=>{if(e.isPrimary===false||e.button>0)return;closeSwipeRows(row);gesture={id:e.pointerId,x:e.clientX,y:e.clientY,base:row.classList.contains('swipe-open')?-80:0,axis:''}});
  entry.addEventListener('pointermove',e=>{if(!gesture||e.pointerId!==gesture.id)return;const dx=e.clientX-gesture.x,dy=e.clientY-gesture.y;if(!gesture.axis&&Math.max(Math.abs(dx),Math.abs(dy))>10){gesture.axis=Math.abs(dx)>Math.abs(dy)*1.3?'x':'y';if(gesture.axis==='x')try{entry.setPointerCapture(e.pointerId)}catch(_){}}if(gesture.axis!=='x')return;row.classList.add('swipe-dragging');e.preventDefault();entry.style.transform=`translateX(${Math.max(-80,Math.min(0,gesture.base+dx))}px)`;suppressUntil=Date.now()+400});
  const finish=e=>{if(!gesture||e.pointerId!==gesture.id)return;if(gesture.axis==='x'){const open=e.type!=='pointercancel'&&gesture.base+e.clientX-gesture.x<-36;setSwipeOpen(row,open);suppressUntil=Date.now()+400}gesture=null};
  // Android implicitly captures the original text/icon target. Its release bubbles
  // when capture moves to this button; that is not cancellation of our gesture.
  entry.addEventListener('pointerup',finish);entry.addEventListener('pointercancel',finish);entry.addEventListener('lostpointercapture',e=>{if(e.target===entry&&gesture){row.classList.remove('swipe-dragging');entry.style.removeProperty('transform');gesture=null}});
  entry.addEventListener('click',e=>{if(Date.now()<suppressUntil||row.classList.contains('swipe-open')){e.preventDefault();e.stopImmediatePropagation();if(Date.now()>=suppressUntil)setSwipeOpen(row,false)}},true);
  row.addEventListener('keydown',e=>{if(e.key==='Escape')setSwipeOpen(row,false)});
  const activateDelete=()=>{if(row.classList.contains('swipe-open')&&!remove.disabled)deleteEntry(Number(remove.dataset.deleteId),remove.dataset.deleteTask==='true')};
  let deletePress=null,pointerHandled=false;
  remove.addEventListener('pointerdown',e=>{pointerHandled=true;if(e.isPrimary===false||e.button>0||remove.disabled||!row.classList.contains('swipe-open'))return;deletePress={id:e.pointerId,x:e.clientX,y:e.clientY,moved:false};try{remove.setPointerCapture(e.pointerId)}catch(_){}});
  remove.addEventListener('pointermove',e=>{if(deletePress?.id===e.pointerId&&Math.hypot(e.clientX-deletePress.x,e.clientY-deletePress.y)>10)deletePress.moved=true});
  remove.addEventListener('pointercancel',()=>{deletePress=null});
  // Recent Android WebViews can omit click immediately after a swipe. Activate
  // a genuine tap on pointer-up; ignore its later compatibility click.
  remove.addEventListener('pointerup',e=>{if(deletePress?.id!==e.pointerId)return;const press=deletePress;deletePress=null;const r=remove.getBoundingClientRect();if(press.moved||Math.hypot(e.clientX-press.x,e.clientY-press.y)>10||e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)return;e.preventDefault();activateDelete()});
  remove.onclick=e=>{if(!pointerHandled||e.detail===0)activateDelete()};
 });
}
$('entries').addEventListener('pointerdown',e=>{if(!e.target.closest('.swipe-row'))closeSwipeRows()});
$('entries').addEventListener('pointerdown',e=>{if(e.isPrimary!==false)ledgerTouchActive=true},true);
function finishLedgerTouch(){ledgerTouchActive=false;if(ledgerRenderPending){ledgerRenderPending=false;setTimeout(()=>render(),80)}}
document.addEventListener('pointerup',finishLedgerTouch,true);document.addEventListener('pointercancel',finishLedgerTouch,true);window.addEventListener('blur',finishLedgerTouch);
function openTask(id,anchor=null){if(recordPanelClosing)closeRecordPanel(false);recordReturnControl=document.activeElement;editorBaseline=null;const t=recognitionTasks.find(t=>t.id===id);if(!t){notify('识别记录已不存在');return}if(t.recordId){openRecord(t.recordId,false,anchor);return}draft={id:0,recognitionTaskId:t.id,taskStatus:t.status,source:t.source,captureMode:/^(page_auto|wechat_auto|payment_auto)/.test(String(t.origin||''))?'page':'',amount:'',merchant:'',category:'其他',direction:'EXPENSE',occurredAt:t.createdAt,note:'',reason:t.message,state:'REVIEW',rawText:''};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importAi=false;importError=t.status==='FAILED'?t.message:'';previewUrl=t.hasScreenshot?'https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg':'';updateEditor();showRecordPanel(anchor);remember()}
function syncTaskEditor(){if((!recordPanelOpen&&page!=='import')||!draft?.recognitionTaskId)return;const t=recognitionTasks.find(t=>t.id===draft.recognitionTaskId);if(!t)return;if(t.recordId&&working){const r=records.find(r=>r.id===t.recordId);if(r){applyRecord(r);remember()}return}if(t.status!==draft.taskStatus||(!previewUrl&&t.hasScreenshot)){draft={...draft,...readDraft(),taskStatus:t.status,reason:t.message};working=['CAPTURING','QUEUED','RECOGNIZING'].includes(t.status);importError=t.status==='FAILED'?t.message:'';if(t.hasScreenshot)previewUrl='https://appassets.androidplatform.net/task-capture/'+t.id+'.jpg';updateEditor();remember()}}
function capsuleBounds(){return {left:innerWidth/2-80,top:innerHeight-90,width:160,height:52}}
function fluidPanel(panel,origin,reverse=false,done=()=>{}){
 FluidMotion.run(panel,origin,reverse,done,$('record-shade'));
}
function showRecordPanel(origin){if(page==='import')go('ledger');if(recordPanelOpen)return;closeSheet(false);const panel=$('record-panel');recordAnchor=origin?{left:origin.left,top:origin.top,width:origin.width,height:origin.height}:capsuleBounds();recordHome=document.createComment('record-editor-home');$('import').before(recordHome);panel.querySelector('.record-panel-content').append($('import'));recordPanelOpen=true;panel.hidden=false;panel.open=true;$('record-shade').hidden=false;PanelFocus.activate(panel,recordReturnControl);fluidPanel(panel,recordAnchor);remember()}
function closeRecordPanel(animate=true,done=()=>{}){const panel=$('record-panel');if(!panel.open){done();return}recordPanelOpen=false;recordPanelClosing=true;const finish=()=>{FluidMotion.stop(panel);panel.removeAttribute('style');panel.classList.remove('morphing');panel._fade?.cancel();panel._fade=null;panel.querySelector('.record-panel-content').style.opacity='1';panel.hidden=true;panel.open=false;$('capture-preview').removeAttribute('src');$('capture-gallery').innerHTML='';$('record-shade').hidden=true;document.querySelector('.workspace').removeAttribute('aria-hidden');if(recordHome){recordHome.replaceWith($('import'));recordHome=null}PanelFocus.release(panel);recordPanelClosing=false;remember();done()};if(animate)fluidPanel(panel,recordAnchor,true,finish);else finish()}
function settingsHelp(){showSheet('如何记账',`<div class="settings-help"><h3>支付成功，自动记支出</h3><p>开启微信或支付宝开关，按步骤开启页面识别权限。看到支付成功页面时会自动截图，识别成功后直接入账。</p><h3>没抓到，摇一摇补录</h3><p>打开单笔支付结果或账单详情，摇动手机补录。红包、快速返回等没有停留在成功页的交易，也可以用这个方式记录。</p><h3>收入由你主动记录</h3><p>自动识别只记录支出；收入可手动记账、导入截图或摇一摇记录。</p><h3>记录保存在本机</h3><p>识别在本机完成，无需配置，截图不上传。账单和商户图标保存在本机。截图由应用自动压缩和定期清理，清理截图不会删除账单。</p></div>`)}
function drawSettings(){
 for(const toggle of document.querySelectorAll('[data-payment-app]')) {
  const app=(automatic.applications||[]).find(a=>a.packageName===toggle.dataset.paymentApp);
  toggle.setAttribute('aria-checked',String(!!(automatic.enabled&&app?.selected)));
  toggle.disabled=!!app&&!app.installed&&!app.selected;
  toggle.title=app&&!app.installed?'请先安装'+app.label:'';
 }
 const names=[...new Set([...categoryGroups('expense').map(g=>g.name),...customTop('expense').map(c=>c.name)])];
 for(const select of document.querySelectorAll('[data-payment-default-category]')){
  const app=(automatic.applications||[]).find(a=>a.packageName===select.dataset.paymentDefaultCategory);
  select.innerHTML='<option value="">不设置</option>'+names.map(name=>`<option value="${escapeText(name)}">${escapeText(categoryLabel(name,'expense'))}</option>`).join('');
  select.value=names.includes(app?.defaultCategory)?app.defaultCategory:'';
 }
 $('automatic-status-label').textContent=automatic.enabled?(!channels.ocr?.permitted?'等待页面识别授权':automationRunning?'已开启 · 仅识别所选应用的支付成功页':'正在启动识别服务'):'首次开启，将引导完成页面识别授权';
 for(const toggle of document.querySelectorAll('[data-channel]')){
  const key=toggle.dataset.channel,state=channels[key]||{enabled:false,permitted:false};
  toggle.setAttribute('aria-checked',String(!!state.enabled));
  let label=state.enabled?'已开启':'已关闭';
  if(state.enabled&&!state.permitted)label='等待授权';
  else if(state.enabled&&state.permitted)label=key==='ocr'?(captureHealth.shakeMessage||'正在启动摇动监听'):key==='sms'?'等待交易短信':state.connected?'已连接':'等待连接';
  const detail=!state.enabled&&state.permitted?'系统仍授权':key==='ocr'?(state.enabled?'检查后台设置':'截图识别'):key==='sms'?'银行交易短信':'交易通知';
  const copy=toggle.dataset.channel==='ocr'?document.querySelector('[data-channel-info=ocr]'):toggle.parentElement.querySelector('.setting-copy');
  copy.querySelector('.permission').textContent=`${label} · ${detail}`;
  copy.setAttribute('aria-label',`${toggle.getAttribute('aria-label')}，${label}，${detail}`);
 }
 drawVisionAi();
}
function drawVisionAi(){
 const vision=visionAi||{},providers=vision.providers||[],providerSelect=$('vision-ai-provider');
 providerSelect.innerHTML=providers.map(p=>`<option value="${escapeText(p.id)}">${escapeText(p.label)}</option>`).join('');
 providerSelect.value=providers.some(p=>p.id===vision.provider)?vision.provider:(providers[0]?.id||'custom');
 $('vision-ai-toggle').setAttribute('aria-checked',String(!!vision.enabled));
 // 总开关控制 AI 是否可用，能力开关只控制视觉识别；旧数据默认开启。
 const visionEnabled=vision.visionEnabled!==false;
 $('vision-ai-capability').setAttribute('aria-checked',String(visionEnabled));
 $('vision-ai-retries').innerHTML=[0,1,2,3].map(n=>`<option value="${n}">${n} 次</option>`).join('');
 $('vision-ai-retries').value=String(vision.retries??1);
 $('vision-ai-consent').checked=!!vision.consent;
 // 输入框只在首次渲染时回填，避免覆盖用户正在编辑的内容。
 if(!visionFormLoaded){visionFormLoaded=true;$('vision-ai-base-url').value=vision.baseUrl||'';$('vision-ai-model').value=vision.model||''}
 $('vision-ai-api-key').value='';
 const keyBroken=!!vision.keyBroken;
 $('vision-ai-api-key').placeholder=keyBroken?'Key 已失效，请重新填写':(vision.hasApiKey?'已保存，留空表示不修改':'请填写 API Key');
 $('vision-ai-note').textContent=vision.testing?'正在测试连接…':(vision.testResult||(keyBroken?'保存的 Key 已无法读取，请重新填写并保存':''));
 // 设置页入口复用同一份状态，避免进入子页才能看到是否已开启。
 $('vision-ai-entry-state').textContent=keyBroken?'需重新填写 Key':(vision.enabled&&visionEnabled?'已开启':'未开启');
}
function drawMerchantProfiles(){
 const list=$('merchant-profiles-list');
 // 只展示商户名、分类和更新时间，不展示标签备注等私密内容。
 list.innerHTML=merchantProfiles.length?merchantProfiles.map(p=>`<div class="merchant-profile"><div class="merchant-profile-copy"><b>${escapeText(p.name||'未命名商户')}</b><span>${escapeText(p.category||'其他')} · ${p.direction==='INCOME'?'收入':'支出'}</span></div><button type="button" class="merchant-profile-delete" data-profile-key="${escapeText(p.key)}" data-profile-direction="${escapeText(p.direction)}" aria-label="删除 ${escapeText(p.name||'商户')} 的档案">删除</button></div>`).join(''):'<p class="merchant-profiles-empty">还没有商户档案。修改一次账单分类后，这里会出现记录。</p>';
 $('merchant-profiles-entry-state').textContent=merchantProfiles.length?merchantProfiles.length+' 个':'';
 $('merchant-profiles-note').textContent='';
 list.querySelectorAll('[data-profile-key]').forEach(button=>button.onclick=()=>{
  if(!native?.deleteMerchantProfile){notify('请在 Android 应用中管理');return}
  try{const result=JSON.parse(native.deleteMerchantProfile(button.dataset.profileKey,button.dataset.profileDirection));if(result.ok){notify('已删除');refresh();drawMerchantProfiles()}else notify(result.error||'删除失败')}catch(_){notify('删除失败，请重试')}
 });
}
function drawChart(list,now=new Date(),aggregated=null){
 const [year,mo]=month.split('-').map(Number),days=new Date(year,mo,0).getDate(),current=localMonth(now.getTime());
 const eligible=list.filter(r=>r.state==='POSTED'&&localMonth(r.occurredAt)===month&&Number.isSafeInteger(r.amountCents)&&r.amountCents>0&&['INCOME','EXPENSE'].includes(r.direction));
 // Current months stop at today, except explicitly dated future records. Past months use the full month.
 const lastDay=month<current?days:Math.max(month===current?now.getDate():1,...(aggregated?aggregated.map(r=>r.day):eligible.map(r=>new Date(r.occurredAt).getDate())));
 const mode=filter==='income'?'income':'expense',name=mode==='income'?'累计收入':'累计支出',values=Array(lastDay).fill(0);
 if(aggregated)aggregated.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[r.day-1]+=r.amount);else eligible.filter(r=>r.direction===(mode==='income'?'INCOME':'EXPENSE')).forEach(r=>values[new Date(r.occurredAt).getDate()-1]+=statisticalAmount(r));
 let sum=0;const cumulative=[0,...values.map(v=>sum+=v)];
 // A simple sparkline: zero at the beginning, cumulative values with a little headroom.
 const max=Math.max(sum,100)*1.08,y=v=>54-v/max*46,points=cumulative.map((v,i)=>[i*250/lastDay,y(v)]),zero=y(0);
 const path=points.map(([x,y],i)=>`${i?'L':'M'}${x.toFixed(2)} ${y.toFixed(2)}`).join(' '),svg=document.querySelector('.chart svg');
 svg.querySelectorAll('path')[0].setAttribute('d',`${path} V${zero} H0Z`);svg.querySelectorAll('path')[1].setAttribute('d',path);
 svg.querySelector('g').innerHTML=[0,lastDay].map(d=>`<circle cx="${points[d][0]}" cy="${points[d][1]}" r="1.5"/>`).join('');
 svg.setAttribute('role','img');svg.setAttribute('aria-label',`${year}年${mo}月每日${name}，月初从零开始，截至${mo}月${lastDay}日，${name}${money(sum)}元。仅计入已确认账单。`);
 let caption=document.querySelector('.trend-caption');if(!caption){caption=document.createElement('button');caption.className='trend-caption';caption.type='button';document.querySelector('.chart').prepend(caption)}caption.textContent=`每日${name} · 查看明细`;caption.onclick=showTrendDetails;caption.setAttribute('aria-label',`查看每日${name}明细`);
 const buckets=Array(8).fill(0);values.forEach((v,i)=>buckets[Math.min(7,Math.floor(i/lastDay*8))]+=v);const peak=Math.max(1,...buckets);
 $('home-bars').innerHTML=buckets.map((v,i)=>`<i style="height:${v?Math.max(6,v/peak*51):3}px;--bar-index:${i}" aria-hidden="true"></i>`).join('');
 $('home-bars').setAttribute('aria-label',`${name}${money(sum)}元，按日期分为八段`);
 svg.dataset.endDay=lastDay;svg.dataset.endCents=sum;svg.dataset.maxCents=max;svg.dataset.dailyCents=JSON.stringify(cumulative);
}
function showTrendDetails(){
 const svg=document.querySelector('.chart svg'),last=Number(svg.dataset.endDay),[year,mo]=month.split('-').map(Number),list=monthRecords(),mode=filter==='income'?'income':'expense',label=mode==='income'?'收入':'支出';let cumulative=0;
 const rows=Array.from({length:last},(_,i)=>{const day=i+1,total=ledgerView?.summary?.days?ledgerView.summary.days.filter(r=>r.day===day&&r.direction===(mode==='income'?'INCOME':'EXPENSE')).reduce((s,r)=>s+r.amount,0):sums(list.filter(r=>new Date(r.occurredAt).getDate()===day))[mode];cumulative+=total;return `<tr><th scope="row">${mo}/${day}</th><td>${money(total)}</td><td>${money(cumulative)}</td></tr>`}).join('');
 showSheet(`${year}年${mo}月每日${label}`,`<div class="trend-curve">${svg.outerHTML}</div><p class="sheet-copy">仅计入已确认${label}账单。月初从 0 开始，逐日累加${label}金额；待确认及失败的识别不计入。</p><div class="trend-table-wrap"><table class="trend-table"><thead><tr><th scope="col">日期</th><th scope="col">当日${label}（元）</th><th scope="col">累计${label}（元）</th></tr></thead><tbody>${rows}</tbody></table></div>`);
}

function refresh(){
 if(!native){render();return true}
 try{
  const scope=listScope();
  const result=JSON.parse(native.snapshotFirst?native.snapshotFirst(month,query,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshotView?native.snapshotView(month,query,viewLimit,filter==='income'?'INCOME':'EXPENSE',viewKey):native.snapshot());
  if(result.error||result.ok===false)throw Error(result.error);
  if(result.unchanged)return false;
  const retainTail=!!native.snapshotFirst&&loadedScope===scope&&dataRevision===result.dataRevision&&records.length>(result.records||[]).length;
  const previousView=ledgerView;
  records=retainTail?[...result.records,...records.slice(result.records.length)]:result.records;
  viewKey=result.viewKey||'';dataRevision=result.dataRevision||'';loadedScope=scope;
  ledgerView=result.ledgerView||null;
  if(retainTail&&ledgerView){ledgerView.hasMore=previousView.hasMore;ledgerView.nextCursor=previousView.nextCursor}
  recognitionTasks=result.recognitionTasks||[];streak=result.streak||null;channels=result.channels;accounts=result.accounts||[];bankOptions=result.bankOptions||[];customCategories=result.customCategories||{expense:[],income:[]};categoryTree=result.categoryTree||{expense:[],income:[]};categoryNames=result.categoryNames||{expense:{},income:{}};if(result.categoryMigration&&!categoryMigrationNotified){categoryMigrationNotified=true;notify(`分类已升级，共调整 ${result.categoryMigration.changed} 笔账单`)};automationRunning=!!result.automationRunning;automatic=result.automatic||{enabled:false,applications:[]};visionAi=result.visionAi||{};cloudBackup=result.cloudBackup||{};merchantProfiles=result.merchantProfiles||[];screenshotStorage=result.screenshotStorage||{};captureHealth=result.captureHealth||{enabled:false,ready:false};
  categoryIcons=result.categoryIcons||{expense:{},income:{}};categoryIconChoices=result.categoryIconChoices||[];
  MonthlyBudget.update(result.monthlyBudgetCents);
  showUndo(result.pendingDeletion);render();syncTaskEditor();syncRecordHistory();return true;
 }catch(_){notify('账本读取失败，请重试');return false}
}
function loadMoreRecords(){
 if(loadingPage)return;
 if(!native?.recordPage){viewLimit+=200;refresh();return}
 const cursor=ledgerView?.nextCursor;if(!cursor)return;
 loadingPage=true;
 try{
  const result=JSON.parse(native.recordPage(month,query,filter==='income'?'INCOME':'EXPENSE',cursor.occurredAt,cursor.id,dataRevision));
  if(!result.ok)throw Error(result.error);
  if(result.reset){viewKey='';refresh();notify('账本已更新，请继续加载');return}
  const knownIds=new Set(records.map(r=>r.id));records.push(...result.records.filter(r=>!knownIds.has(r.id)));
  ledgerView.hasMore=result.ledgerView.hasMore;ledgerView.nextCursor=result.ledgerView.nextCursor;render();
 }catch(_){notify('更多账单读取失败，请重试')}finally{loadingPage=false}
}
function newDraft(){editorBaseline=null;draft={id:0,amount:'',direction:'EXPENSE',merchant:'',category:'餐饮',occurredAt:Date.now(),note:'',state:'REVIEW',source:'MANUAL',reason:'',rawText:''};previewUrl='';importError='';updateEditor()}
function recordWithDetails(record){
 if(record._detailsLoaded||!native?.recordDetails)return {...record};
 try{const details=JSON.parse(native.recordDetails(record.id));if(!details.ok)throw Error(details.error);return {...record,...details.record,rawText:details.rawText,history:details.history}}
 catch(_){notify('详情读取失败，请重新打开');return {...record,history:[],rawText:''}}
}
function syncRecordHistory(){
 if(!draft?.id||(!recordPanelOpen&&page!=='import'))return;
 const current=records.find(r=>r.id===draft.id);if(!current)return;
 const revision=r=>JSON.stringify([r._storedCategory??r.category,r.refund,r.historyRevision,r.hasScreenshot,r._storedMerchant??r.merchant,r.hasMerchantIcon,r.merchantIconKey,r.merchantIconRevision,r.iconStatus,r.paymentProvider,r.tags,r.requiresReimbursement]);
 if(revision(current)===revision(draft))return;
 const wasDirty=editorDirty(),edits=readDraft(),financialChanged=current.amountCents!==draft.amountCents;
 const merchant=edits.merchant===(draft._storedMerchant??draft.merchant)?current.merchant:edits.merchant;
 const tags=JSON.stringify(edits.tags)===JSON.stringify(draft.tags||[])?current.tags:edits.tags;
 const requiresReimbursement=edits.requiresReimbursement===!!draft.requiresReimbursement?!!current.requiresReimbursement:edits.requiresReimbursement;
 const category=edits.category===(draft._storedCategory??draft.category)?current.category:edits.category;
 draft={...draft,...recordWithDetails(current),...edits,merchant,category,tags,requiresReimbursement,_storedMerchant:current.merchant,_storedCategory:current.category,amount:financialChanged?String(current.amountCents/100):edits.amount};
 updateEditor();if(!wasDirty)editorBaseline=JSON.stringify(readDraft());remember();
}
function readDraft(){return {merchant:$('merchant').value,category:$('category').dataset.value,amount:$('amount').value,direction:$('direction').dataset.value,occurredAt:draft&&(draft.refund||localTime(draft.occurredAt)===$('occurred-at').value)?draft.occurredAt:new Date($('occurred-at').value).getTime(),note:$('note').value,tags:BillLabels.read(),requiresReimbursement:$('reimbursement-yes').getAttribute('aria-pressed')==='true',...(draft?.accountSelectionSpecified?{accountUid:draft.accountUid}:{})}}
function updateEditor(){if(!draft)return;$('merchant').value=draft.merchant||'';$('category').dataset.value=draft.category||'其他';$('occurred-at').value=localTime(draft.occurredAt||Date.now());updateTimeChip();$('amount').parentElement.classList.remove('error-field');$('amount').value=draft.amount??(draft.amountCents!=null?String(draft.amountCents/100):'');$('note').value=draft.note||'';$('direction').dataset.value=draft.direction||'EXPENSE';$('direction').textContent=draft.direction==='INCOME'?'收入':'支出';updateAmountSign();$('source-label').textContent=draft.captureMode==='page'?'交易自动识别':({OCR:'摇一摇识别',IMAGE:'截图识别',SMS:'短信记账',NOTIFICATION:'通知记账',MANUAL:'手动记账'})[draft.source]||'';
 BillLabels.renderEditor(draft,working);
 document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>{button.setAttribute('aria-pressed',String((button.dataset.reimbursement==='true')===!!draft.requiresReimbursement));button.disabled=working});
 const posted=draft.state==='POSTED';
 const editor=$('import'),automatic=['SMS','NOTIFICATION'].includes(draft.source),aiRecord=['OCR','IMAGE'].includes(draft.source);
 editor.classList.toggle('standard-record',!!draft.id&&(automatic||draft.source==='MANUAL'));editor.classList.toggle('ai-record',aiRecord);editor.classList.toggle('posted-record',posted);
 editor.classList.toggle('compact-record',!!(draft.id||draft.recognitionTaskId));
 const hero=editor.querySelector('.record-hero');hero.hidden=!draft.id;hero.innerHTML=draft.id?ledgerIcon(draft):'';
 const original=$('original-message');original.hidden=true;original.querySelector('p').textContent=draft.rawText||'';
document.querySelector('#import .pending').textContent=draft.recognitionTaskId?(draft.taskStatus==='RECOGNIZING'?(importAi?'AI 识别中':'正在识别'):(taskNames[draft.taskStatus]||'识别记录')):(posted?'已入账':'待确认');$('editor-title').textContent=captureName(draft)||'手动记账';$('delete-record').hidden=(!draft.id&&!draft.recognitionTaskId)||working;$('delete-record').textContent=draft.recognitionTaskId?'删除识别记录':'删除账单';$('raw-text-button').hidden=!draft.rawText;document.querySelector('.editor-tools').style.display=draft.rawText?'flex':'none';$('review-reason').hidden=posted||!draft.reason;$('review-reason').textContent=draft.reason||'';
 const scanner=document.querySelector('.scanner');scanner.hidden=draft.source==='MANUAL'&&!!draft.id;const canPick=!working&&!draft.id&&!draft.recognitionTaskId,canView=!!previewUrl&&!working;scanner.setAttribute('aria-disabled',String(!canPick&&!canView));scanner.setAttribute('aria-label',canView?'查看原始截图':canPick?'选择支付截图':'暂无原始截图');scanner.tabIndex=canPick||canView?0:-1;scanner.classList.toggle('placeholder',!previewUrl);scanner.classList.toggle('has-preview',!!previewUrl);$('capture-preview').hidden=!previewUrl;if(previewUrl)$('capture-preview').src=previewUrl;else $('capture-preview').removeAttribute('src');
 document.querySelector('.scanning').textContent=working?(draft.taskStatus==='CAPTURING'?'正在获取账单截图…':draft.taskStatus==='QUEUED'?'已获取截图，等待识别…':(importAi?'AI 识别中…':'正在识别账单…')):importError||(previewUrl?'本次识别截图 · 请核对记账信息':draft.id?(draft.source==='OCR'||draft.source==='IMAGE'?'这笔历史记录未保存原始截图，可查看识别原文并核对字段':'此记录来自'+(captureName(draft)||'手动记账')+'，没有截图'):'点击上方选择支付截图，自动识别');
 document.querySelector('.scanner').classList.toggle('no-record-image',!!(draft.id||draft.recognitionTaskId)&&!previewUrl);
 document.querySelector('#import .page-title h1').textContent=draft.recognitionTaskId?'识别记录':draft.id?'账单详情':'截图智能导入';
 document.querySelector('#import .subtitle').textContent=draft.id?(posted?'已自动入账，可编辑或删除':'请补全提示项后保存'):'主动选择支付截图，自动识别后本地记账';
 document.querySelector('#import .subtitle').hidden=!!draft.id;
 document.querySelector('.scanning').classList.toggle('recognition-error',!!importError);document.querySelector('.scanning').hidden=!!draft.id||!!draft.recognitionTaskId&&!working;document.querySelector('.dots').hidden=!!draft.id;
 document.querySelectorAll('.dots span').forEach((e,i)=>e.classList.toggle('active',working?i===0:i===1));scanner.classList.toggle('working',working);
 const refundPending=!!draft.refund&&!posted;
 document.querySelector('#import-form .primary').disabled=working;document.querySelector('#import-form .primary').hidden=refundPending;document.querySelector('#import-form .primary').textContent=working?'识别中，请稍候':posted?'保存修改':'确认记账';document.querySelectorAll('#merchant,#amount,#note,#category,#time-label').forEach(e=>e.disabled=working);
 $('amount').readOnly=!!draft.refund;$('amount-calc').disabled=working||!!draft.refund;$('amount').min=posted&&draft.refund?'0':'0.01';$('merchant').readOnly=!!draft.refund;$('time-label').disabled=working||!!draft.refund;
 $('category').setAttribute('aria-label',draft.refund?'修改分类':'修改分类与收支方向');
 $('refund-match').hidden=!refundPending||!(draft.refundCandidateCount>0);$('refund-match').disabled=working;
 $('refund-summary').hidden=!draft.refund;
 if(draft.refund){const r=draft.refund;$('refund-summary').textContent=refundPending?`原付 ¥${money(r.originalAmountCents)} · ${r.mode==='single'?'本次':'累计'}成功退款 ¥${money(r.refundedCents)}`:`${r.refundedCents===r.originalAmountCents?'已全额退款 · ':''}原付 ¥${money(r.originalAmountCents)} · 已退 ¥${money(r.refundedCents)} · 实付 ¥${money(draft.amountCents)}`}
 renderCaptureGallery();RecordExperience.render();
}
function historyKind(item){return ({payment:'付款截图',payment_supplement:'补充截图',refund_pending:'退款截图',partial_refund:'退款截图',full_refund:'退款截图',refund_supplement:'退款补图'})[item.kind]||'账单截图'}
function renderCaptureGallery(){
 const history=draft?.history||[],section=$('capture-gallery'),scroll=section.querySelector('.capture-thumbnails')?.scrollLeft||0;
 section.hidden=!draft?.id||history.length===0||draft.source==='MANUAL';
 if(section.hidden){section.innerHTML='';return}
 document.querySelector('.scanner').hidden=true;
 const available=history.filter(item=>item.hasScreenshot).length;
 section.innerHTML=`<div class="capture-gallery-heading"><b>原始截图 <span>${available} 张</span></b><small>${history.length>2?'左右滑动 · 点击放大':'点击放大'}</small></div><div class="capture-thumbnails" tabindex="0" aria-label="账单截图，可左右滑动">${history.map(item=>`<button type="button" class="history-image${item.hasScreenshot?'':' missing-image'}" data-history-sequence="${item.sequence}" aria-label="查看${historyKind(item)}，第 ${item.sequence} 张">${item.hasScreenshot?`<img loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}"/>`:'<i class="fa-regular fa-image" aria-hidden="true"></i>'}<span><b>${historyKind(item)}</b><small>${item.hasScreenshot?'点击查看':'未保存或已清理'}</small></span></button>`).join('')}</div>`;
 section.querySelector('.capture-thumbnails').scrollLeft=scroll;
 section.querySelectorAll('[data-history-sequence]').forEach(button=>button.onclick=()=>viewHistory(Number(button.dataset.historySequence)));
}
function viewHistory(sequence){
 const history=draft?.history||[],index=history.findIndex(item=>item.sequence===sequence);if(index<0)return;
 showSheet('原始截图',`<div id="capture-pages" class="capture-pages" tabindex="0" aria-label="左右滑动切换截图">${history.map(item=>`<figure class="capture-page">${item.hasScreenshot?`<img class="capture-full" loading="lazy" src="https://appassets.androidplatform.net${escapeText(item.screenshotUrl)}" alt="${historyKind(item)}，第 ${item.sequence} 张"/>`:'<p class="sheet-copy">本次截图未保存或已清理。</p>'}</figure>`).join('')}</div><div class="capture-navigation"><button type="button" id="capture-previous" aria-label="上一张截图">‹</button><span id="capture-position" role="status" aria-live="polite"></span><button type="button" id="capture-next" aria-label="下一张截图">›</button></div><div id="capture-description"></div>`);
 $('sheet').classList.add('capture-viewer');
 const pages=$('capture-pages');let current=index;
 const describe=()=>{const item=history[current];$('sheet-title').textContent=`${historyKind(item)} · ${current+1} / ${history.length}`;$('capture-position').textContent=`${current+1} / ${history.length}`;$('capture-previous').disabled=current===0;$('capture-next').disabled=current===history.length-1;$('capture-description').innerHTML=`<p class="capture-caption">${localTime(item.at).replace('T',' ')}${item.refundedCents?` · 已退 ¥${money(item.refundedCents)} · 实付 ¥${money(item.amountCents)}`:''}</p>${item.rawText?`<details class="capture-original"><summary>查看识别原文</summary><div class="raw-text">${escapeText(item.rawText)}</div></details>`:''}`};
 const move=delta=>pages.scrollTo({left:Math.max(0,Math.min(history.length-1,current+delta))*pages.clientWidth,behavior:matchMedia('(prefers-reduced-motion: reduce)').matches?'auto':'smooth'});
 $('capture-previous').onclick=()=>move(-1);$('capture-next').onclick=()=>move(1);
 pages.onkeydown=e=>{if(e.key==='ArrowLeft'||e.key==='ArrowRight'){e.preventDefault();move(e.key==='ArrowLeft'?-1:1)}};
 pages.onscroll=()=>{const next=Math.max(0,Math.min(history.length-1,Math.round(pages.scrollLeft/Math.max(1,pages.clientWidth))));if(next!==current){current=next;describe()}};
 pages.scrollLeft=index*pages.clientWidth;describe();
}
function chooseRefundTarget(){if(!native||!draft?.id)return;try{const result=JSON.parse(native.refundCandidates(draft.id));if(!result.ok){notify(result.error||'无法读取原账单');return}showSheet('选择退款对应的原账单',`<p class="sheet-copy">核对商户、原付款金额和时间，确认后将更新原账单，并保留两次识别截图。</p>${result.candidates.map(r=>`<button type="button" class="sheet-row" data-refund-target="${r.id}"><span>${escapeText(r.merchant)}<br><small>${localTime(r.occurredAt).replace('T',' ')} · 原付 ¥${money(r.originalAmountCents)}</small></span><span>选择 ›</span></button>`).join('')||'<p class="sheet-copy">没有找到可关联的原账单。请先记录原付款，或核对支付平台和原付款金额后重新识别。</p>'}`);document.querySelectorAll('[data-refund-target]').forEach(button=>button.onclick=()=>confirmRefundTarget(Number(button.dataset.refundTarget)))}catch(_){notify('读取失败，请稍后重试')}}
function confirmRefundTarget(targetId){const target=records.find(r=>r.id===targetId);if(!draft?.refund||!target)return;const pendingId=draft.id;showSheet('确认更新原账单？',`<p class="sheet-copy">${escapeText(target.merchant)} · ${localTime(target.occurredAt).replace('T',' ')}<br>原付 ¥${money(draft.refund.originalAmountCents)}，${draft.refund.mode==='single'?'本次':'累计'}成功退款 ¥${money(draft.refund.refundedCents)}。将按原账单已记录的退款核算实付金额，重复退款不会再次扣减，原分类和备注继续保留。</p><div class="sheet-actions"><button type="button" id="refund-back">返回选择</button><button type="button" id="confirm-refund" class="primary">确认更新原账单</button></div>`);$('refund-back').onclick=chooseRefundTarget;$('confirm-refund').onclick=()=>{try{const result=JSON.parse(native.confirmRefund(pendingId,targetId));if(!result.ok){notify(result.error||'退款更新失败，请重新核对');return}closeSheet();refresh();const updated=records.find(r=>r.id===result.id);if(updated){applyRecord(updated);remember()}notify(result.updated?'退款已更新，原账单截图已保留':'该退款已记录，无需重复扣减')}catch(_){notify('退款更新失败，请重试')}}}
function updateTimeChip(){$('time-label').textContent=$('occurred-at').value.replace('T',' ').replace(/-/g,'/');$('time-label').title='修改交易时间：'+$('time-label').textContent}
function updateAmountSign(){$('amount-sign').textContent=amountPrefix($('direction').dataset.value==='INCOME')}
function applyRecord(r,keepPreview=false){draft={...recordWithDetails(r),_storedMerchant:r.merchant,_storedCategory:r.category};previewUrl=r.hasScreenshot?'https://appassets.androidplatform.net/record-capture/'+r.id+'.jpg':'';working=false;importError='';updateEditor();editorBaseline=JSON.stringify(readDraft())}
function openRecord(id,keepPreview=false,anchor=null,onReturn=null){
 if(recordPanelClosing)closeRecordPanel(false);
 const control=document.querySelector(`[data-pending="${id}"],[data-record="${id}"]`),origin=anchor||controlBounds(control);
 let r=records.find(x=>x.id===id);
 if(!r&&native?.recordDetails){try{const detail=JSON.parse(native.recordDetails(id));if(detail.ok)r={...detail.record,rawText:detail.rawText,history:detail.history,_detailsLoaded:true}}catch(_){}}
 if(!r){notify('账单已不存在');return false}
 recordReturnAction=onReturn;
 const targetMonth=localMonth(r.occurredAt),targetFilter=r.direction==='INCOME'?'income':'expense';
 // 助手从报告打开账单时，关闭详情应回到原来的筛选弹层。
 const fromAssistant=page==='assistant'&&onReturn;
 if(!fromAssistant&&page!=='stats'&&(month!==targetMonth||filter!==targetFilter)){month=targetMonth;filter=targetFilter;viewLimit=200;viewKey='';refresh()}
 if(!fromAssistant&&page!=='ledger'&&page!=='stats'&&page!=='account-detail')go('ledger');
 recordReturnControl=control||document.activeElement;applyRecord(records.find(x=>x.id===id)||r,keepPreview);showRecordPanel(origin);remember();return true;
}
function pickImage(){if(draft?.id||draft?.recognitionTaskId){notify('原始截图仅供核对，不能替换；请从新增入口导入新截图');return}if(working){notify('正在识别，请稍候');return}if(native)native.importImage();else notify('请在 Android 应用中导入截图')}
function viewOrPickImage(){if(previewUrl&&!working){showSheet('原始截图',`<img class="capture-full" src="${escapeText(previewUrl)}" alt="本笔账单的原始截图"/><p class="sheet-copy">仅供查看，原始截图不可替换。</p>`);$('sheet').classList.add('capture-viewer');return}pickImage()}
function editorDirty(){return !!draft?.id&&editorBaseline!==null&&JSON.stringify(readDraft())!==editorBaseline}
function cancelEditor(force=false){
 if(!force&&editorDirty()){
  showSheet('保留这次修改？','<p class="sheet-copy">账单内容已修改，还没有保存。</p><div class="sheet-actions"><button type="button" id="keep-editing">继续编辑</button><button type="button" id="discard-edits">放弃修改</button></div>');
  $('keep-editing').onclick=()=>closeSheet();$('discard-edits').onclick=()=>{closeSheet(false);cancelEditor(true)};return;
 }
 const returnPage=recordPanelOpen?page:'ledger',returnAction=recordReturnAction;
 recordReturnAction=null;
 const done=()=>{
  draft=null;editorBaseline=null;working=false;previewUrl='';
  // 浏览账单返回时保留图表横向位置和已加载的明细。保存或删除后照常重刷。
  if(returnAction&&!force){returnAction();remember();return}
  go(returnPage);
 };
 if(recordPanelOpen)closeRecordPanel(true,done);else done();
}
function setChannel(key,enabled){if(native){native.setChannel(key,enabled);setTimeout(refresh,100)}else notify('系统权限需要在 Android 应用中开启')}
function revokeChannel(key){if(native){native.revokeChannel(key);setTimeout(refresh,100)}else notify('请在 Android 应用中管理系统授权')}
function privacy(){if(native?.privacyFrom)native.privacyFrom(nativeOrigin(document.querySelector('.privacy-banner')));else if(native)native.privacy();else showSheet('截图与账本保存在本机','<p class="sheet-copy">账单、账户、分类和备注，以及新增、修改、删除操作，均在本机完成和保存。</p><p class="sheet-copy">开启自动识别后，仅在所选应用能明确读取付款成功状态和金额、通过隐私检查后截图记录支出；密码、验证和无法确认的页面跳过。摇一摇也须通过隐私检查。识别在本机完成，截图和账本不上传。</p><p class="sheet-copy">你可随时移除允许识别的应用、暂停识别，或撤销系统授权。</p>')}
function showSheet(title,html){
 if(title!=='账单汇总'&&document.getElementById('report-root'))BillReportUI.closed();
 const panel=$('sheet'),wasOpen=panel.open,wasClosing=sheetClosing;sheetClosing=false;panel.classList.remove('sheet-closing','capture-viewer','native-picker-sheet','account-editor-sheet','account-picker-sheet');delete panel.dataset.fileOperation;
 RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-title').textContent=title;$('sheet-content').innerHTML=html;$('sheet-content').scrollTop=0;
 if(wasOpen){if(wasClosing||panel._morph)FluidMotion.run(panel,sheetAnchor,false,()=>{},null);return}
 sheetAnchor=clickOrigin()||capsuleBounds();panel._returnControl=lastControl;panel.classList.add('fluid-pending');panel.showModal();
 // Establish the transparent backdrop before removing the pending state.
 getComputedStyle(panel,'::backdrop').opacity;
 // Delay one frame so callers can finish bank fields, image-viewer class and title.
 requestAnimationFrame(()=>{if(panel.open&&!sheetClosing){if(panel.classList.contains('bill-receipt-screen'))FluidMotion.stop(panel);else FluidMotion.run(panel,sheetAnchor,false,()=>{},null)}});
}
function closeSheet(animate=true){
 const panel=$('sheet');if(!panel?.open)return;if(sheetClosing&&animate)return;if(panel.classList.contains('bill-receipt-screen'))animate=false;BillReportUI.closed();sheetClosing=true;panel.classList.add('sheet-closing');
 const finish=()=>{FluidMotion.stop(panel);panel.close();RecordExperience.restoreSupplement();UiScroll.clear($('sheet-content'));$('sheet-content').textContent='';panel.classList.remove('capture-viewer','sheet-closing','native-picker-sheet');sheetClosing=false;if(panel._returnControl?.isConnected)panel._returnControl.focus({preventScroll:true})};
 if(animate)FluidMotion.run(panel,sheetAnchor,true,finish,null);else finish();
}
$('sheet').addEventListener('cancel',e=>{e.preventDefault();if(!BillReportUI.back())closeSheet()});
$('sheet').addEventListener('click',e=>{if(e.target===$('sheet')){const r=$('sheet').getBoundingClientRect();if(e.clientX<r.left||e.clientX>r.right||e.clientY<r.top||e.clientY>r.bottom)closeSheet()}});
function about(){if(native?.aboutFrom)native.aboutFrom(nativeOrigin(document.querySelector('.about-app')));else if(native)native.about();else showSheet('关于花有谱','<p class="sheet-copy">花有谱 · 少点手动，收支有谱</p>')}
function submitDraft(confirmDuplicate=false){if(draft?.refund&&draft.state!=='POSTED'){chooseRefundTarget();return}if(working){notify('正在识别，请稍候');return}const values=readDraft();$('amount').parentElement.classList.remove('error-field');if(!/^\d+(\.\d{1,2})?$/.test(values.amount)||(Number(values.amount)<0||(Number(values.amount)===0&&!(draft?.refund&&draft.state==='POSTED'&&draft.amountCents===0)))){$('amount').parentElement.classList.add('error-field');$('amount').focus();notify('请输入大于零、最多两位小数的金额');return}if(!Number.isFinite(values.occurredAt)){$('occurred-at').focus();notify('请选择有效交易时间');return}if(!native){notify('请在 Android 应用中保存账单');return}const result=JSON.parse(native.save(JSON.stringify({...values,id:draft?.id||0,recognitionTaskId:draft?.recognitionTaskId||0,confirmDuplicate})));if(result.duplicateRequired){showSheet('疑似重复，仍然保存？','<p class="sheet-copy">这笔账单可能已从其他渠道记录，请核对后再确认。</p><div class="sheet-actions"><button onclick="closeSheet()">返回核对</button><button class="primary" id="confirm-duplicate">仍然保存</button></div>');$('confirm-duplicate').onclick=()=>submitDraft(true);return}if(!result.ok){notify(result.error||'保存失败，请重试');return}const edited=draft?.state==='POSTED';filter=values.direction==='INCOME'?'income':'expense';refresh();cancelEditor(true);notify(edited?'修改已保存':'记账成功')}
function restoreState(state){if(!state)return;month=/^\d{4}-\d{2}$/.test(state.month)?state.month:month;filter=state.filter==='income'?'income':'expense';draft=state.draft||null;editorBaseline=typeof state.editorBaseline==='string'?state.editorBaseline:null;if(draft)updateEditor();previewUrl=state.previewUrl||'';if(state.manual){manualType=state.manual.type==='income'?'income':'expense';manualCategory=state.manual.category||'餐饮';$('manual-amount').value=state.manual.amount||'';$('manual-note').value=state.manual.note||'';$('manual-note-count').textContent=$('manual-note').value.length+'/500'}statsReimbursement=['','required','notRequired'].includes(state.statsReimbursement)?state.statsReimbursement:'';assetsHidden=!!state.assetsHidden;go(['ledger','import','settings','manual','stats','assets','account-detail','vision-ai','merchant-profiles'].includes(state.page)?state.page:'ledger');refresh();if(draft){updateEditor();if(state.recordPanel)showRecordPanel(null)}if(state.manualPanel)beginManual(false);RecordExperience.restore(state.manualSelection);AccountExperience.restore(state.accountDetail);BillReportUI.restore(state.billReport);remember()}
window.LedgerUI={getState,back(){if(BillReportUI.back())return true;if($('stats-reimbursement').open){$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus();return true}if(window.LedgerSetup?.isOpen()){window.LedgerSetup.close();return true}if($('sheet').open){closeSheet();return true}if(manualOpen||manualClosing){if(!manualClosing)closeManual();return true}if(recordPanelOpen||recordPanelClosing){if(!recordPanelClosing)cancelEditor();return true}if(searching){setSearchOpen(false);return true}if(page==='account-detail'){go('assets');return true}if(page==='vision-ai'){go('settings');return true}if(page==='merchant-profiles'){go('settings');return true}if(page!=='ledger'){go('ledger');return true}return false},event(type,data){switch(type){case'csvExportPreview':LedgerExport.result(data);break;case'csvExportError':exportError(data);break;case'csvExportCancelled':showBillExport(typeof data==='string'?JSON.parse(data):data);break;case'billReport':BillReportUI.result(data);break;case'reportExport':BillReportUI.exportResult(data);break;case'fileOperation':if(data){showSheet('文件处理中',`<div class="export-progress" role="status"><span class="recognition-spinner" aria-hidden="true"></span><p>${escapeText(data)}…</p></div>`);$('sheet').dataset.fileOperation='true'}else if($('sheet').dataset.fileOperation){closeSheet();delete $('sheet').dataset.fileOperation}break;case'permissionSetup':window.LedgerSetup?.render(data);break;case'fontScale':document.body.classList.toggle('large-text',data>=1.4);document.body.style.setProperty('--scaled-fab-font',`${35/Math.max(1,data)}px`);break;case'refresh':if(refresh()){if(page==='stats')drawStats();if(page==='assets')drawAssets();if(page==='account-detail')AccountExperience.renderDetail();if(page==='manual')drawCategories()}break;case'navigate':go(data);break;case'message':notify(data);break;case'restoreState':restoreState(data);break;case'openRecord':openRecord(data,true);break;case'preview':previewUrl=data.url;updateEditor();break;case'importStatus':working=!!data.working;importAi=working&&!!data.ai;if(working){newDraft();if(data.taskId){draft.recognitionTaskId=data.taskId;draft.taskStatus='CAPTURING'}go('import')}if(data.error)importError=String(data.error);updateEditor();break;case'importError':working=false;importError=typeof data==='string'?data:String(data?.error||'识别失败，请重新选择截图重试');updateEditor();break}}};
document.querySelectorAll('[data-filter]').forEach(b=>b.onclick=()=>{filter=b.dataset.filter;viewLimit=200;refresh();remember()});
document.querySelectorAll('[data-channel]').forEach(s=>s.onclick=()=>setChannel(s.dataset.channel,s.getAttribute('aria-checked')!=='true'));
$('month').onclick=()=>{showSheet('选择账本月份',`<input id="month-picker" class="month-input" type="month" value="${month}" min="2000-01" max="2100-12"/><div class="sheet-actions"><button id="month-prev">上个月</button><button id="month-next">下个月</button><button class="primary" id="month-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');const move=delta=>{const [y,m]=$('month-picker').value.split('-').map(Number),d=new Date(y,m-1+delta,1);const value=localTime(d.getTime()).slice(0,7);if(value>='2000-01'&&value<='2100-12')$('month-picker').value=value};$('month-prev').onclick=()=>move(-1);$('month-next').onclick=()=>move(1);$('month-apply').onclick=()=>{const value=$('month-picker').value;if(value&&$('month-picker').checkValidity()){month=value;viewLimit=200;refresh();closeSheet();remember()}}};
function categorySheetOptions(type){
 const groups=categoryGroups(type);
 const built=groups.flatMap(g=>[g.name,...g.children.map(c=>categoryValue(g.name,c))]);
 const custom=(customCategories[type]||[]).map(c=>categoryValue(c.parent||c.name,c.parent&&c.name));
 return [...new Set([...built,...custom])].map(value=>[value,categoryLabel(value,type).replace('/',' · ')]);
}
function openCategorySheet(){
 const type=$('direction').dataset.value==='INCOME'?'income':'expense';
 const current=$('category').dataset.value;
 showSheet(draft?.refund?'分类':'分类与收支方向',
  (draft?.refund?'':`<div class="direction-choices"><button type="button" data-direction="EXPENSE" class="${type==='expense'?'active':''}">支出</button><button type="button" data-direction="INCOME" class="${type==='income'?'active':''}">收入</button></div>`)+
  categorySheetOptions(type).map(([value,label])=>{const categoryIcon=iconForCategory(value,type);return `<button class="sheet-row ${value.includes('/')?'sub-category':''}" data-category="${escapeText(value)}"><span class="sheet-row-label">${categoryIcon?`<i class="fa-solid fa-${categoryIcon}" aria-hidden="true"></i>`:''}${escapeText(label)}</span><span>${current===value?'✓':''}</span></button>`}).join(''));
 document.querySelectorAll('[data-direction]').forEach(b=>b.onclick=()=>{$('direction').dataset.value=b.dataset.direction;updateAmountSign();RecordExperience.render();if($('record-more-button'))$('record-more-button').hidden=b.dataset.direction==='INCOME';openCategorySheet();remember()});
 document.querySelectorAll('[data-category]').forEach(b=>b.onclick=()=>{$('category').dataset.value=b.dataset.category;RecordExperience.render();closeSheet();remember()});
 if(draft?.id){const more=document.createElement('button');more.type='button';more.id='record-more-button';more.className='sheet-row';more.hidden=$('direction').dataset.value==='INCOME';more.textContent='标签与更多信息 ›';more.onclick=()=>RecordExperience.showSupplement();$('sheet-content').append(more)}
}
$('category').onclick=()=>openCategorySheet();

$('direction').onclick=()=>{if(draft?.refund)return;const income=$('direction').dataset.value!=='INCOME';$('direction').dataset.value=income?'INCOME':'EXPENSE';$('direction').textContent=income?'收入':'支出';updateAmountSign();remember()};
$('time-label').onclick=()=>{showSheet('修改交易时间',`<input id="time-picker" class="month-input" type="datetime-local" value="${$('occurred-at').value}"/><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="primary" id="time-apply">确定</button></div>`);$('sheet').classList.add('native-picker-sheet');$('time-apply').onclick=()=>{const value=$('time-picker').value;if(value&&$('time-picker').checkValidity()){$('occurred-at').value=value;updateTimeChip();closeSheet();remember()}}};
$('import-form').onsubmit=e=>{e.preventDefault();submitDraft()};$('import-form').oninput=remember;
$('amount-calc').onclick=openAmountCalculator;
// 账单详情金额行：用计算器面板算完后回填，避免用户在系统键盘上心算。
function openAmountCalculator(){
 const current=$('amount').value;
 let expression=/^\d+(\.\d{1,2})?$/.test(current)?current:'';
 showSheet('计算金额',`<div class="amount-calculator"><div class="calc-display"><span id="calc-expression"></span><small id="calc-result"></small></div><div class="calc-keys"><button type="button" data-calc="7">7</button><button type="button" data-calc="8">8</button><button type="button" data-calc="9">9</button><button type="button" data-calc="/">÷</button><button type="button" data-calc="4">4</button><button type="button" data-calc="5">5</button><button type="button" data-calc="6">6</button><button type="button" data-calc="*">×</button><button type="button" data-calc="1">1</button><button type="button" data-calc="2">2</button><button type="button" data-calc="3">3</button><button type="button" data-calc="-">−</button><button type="button" data-calc="0">0</button><button type="button" data-calc=".">.</button><button type="button" data-calc="backspace" aria-label="删除一位"><i class="fa-solid fa-delete-left" aria-hidden="true"></i></button><button type="button" data-calc="+">+</button><button type="button" data-calc="clear" class="calc-wide">清除</button><button type="button" data-calc="equals" class="calc-wide">=</button></div><div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button><button class="primary" id="calc-apply" type="button">填入金额</button></div></div>`);
 const display=$('calc-expression'),result=$('calc-result');
 const render=()=>{display.textContent=expression||'0';const value=AmountExpression.evaluate(expression);result.textContent=/[+\-*/]/.test(expression)&&value!=null?`= ¥ ${value.toFixed(2)}`:''};
 document.querySelectorAll('.calc-keys [data-calc]').forEach(button=>{button.onclick=()=>{const key=button.dataset.calc;if(key==='clear')expression='';else if(key==='equals'){const value=AmountExpression.evaluate(expression);if(value==null){notify('算式无法计算');return}expression=String(value)}else expression=AmountExpression.append(expression,key);render()}});
 $('calc-apply').onclick=()=>{const value=AmountExpression.evaluate(expression);if(value==null){notify('请输入大于零、最多两位小数的金额');return}$('amount').value=String(value);$('amount').dispatchEvent(new Event('input',{bubbles:true}));closeSheet();remember()};
 render();
}
$('refund-match').onclick=chooseRefundTarget;
function merchantIconExplanation(record){
const reason=record?.iconDetails?.match(/(?:^|;\s*)reason=(\w+)/)?.[1];
const cropReason={image_size:'截图大小不符合裁剪要求',image_dimensions:'截图尺寸无效',out_of_bounds:'图标位置超出截图范围',too_small:'图标区域太小',aspect_ratio:'区域比例不符合图标要求',too_large:'图标区域过大',decode_failed:'截图无法读取',no_detail:'定位区域接近纯色，未保存为图标',encode_failed:'图标保存失败',processing_failed:'图标处理失败'}[reason];
return record?.iconStatus==='crop_rejected'&&cropReason?cropReason:{cached:'已使用本机商家图标',saved:'已提取并保存',missing_field:'未找到图标位置',not_visible:'未找到明确的商家图标',invalid_metadata:'图标位置信息无效',wrong_kind:'区域内容不是商家图标',confidence_low:'图标位置不够明确',invalid_box_or_confidence:'图标坐标、单位或置信度无效',crop_rejected:'定位区域未通过图片校验'}[record?.iconStatus];
}
$('raw-text-button').onclick=()=>{const status=merchantIconExplanation(draft);showSheet('识别原文',`${status?`<p class="sheet-copy">商家图标：${escapeText(status)}</p>`:''}<div class="raw-text">${escapeText(draft?.rawText||'')}</div>`)};
function requestDelete(id,task=false){
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 const record=task?recognitionTasks.find(t=>t.id===id):records.find(r=>r.id===id);
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(record?.status)){notify('正在识别，请稍后再删除');return}
 showSheet(task?'删除这次识别记录？':'删除这笔账单？',`<p class="sheet-copy">${task?'删除这次未入账的识别记录及本机截图，不影响其他账单。':`${escapeText(record?.merchant||'这笔账单')}${record?' · ¥ '+money(record.amountCents):''}，删除后将重新计算收支汇总。`}</p><div class="sheet-actions"><button onclick="closeSheet()">取消</button><button class="danger" id="confirm-delete">确认删除</button></div>`);
 $('confirm-delete').onclick=()=>deleteEntry(id,task);
}
function deleteEntry(id,task=false){
 if(!Number.isSafeInteger(id)||id<=0){notify('记录编号无效');return}
 if(task&&['CAPTURING','QUEUED','RECOGNIZING'].includes(recognitionTasks.find(t=>t.id===id)?.status)){notify('正在识别，请稍后再删除');return}
 if(!native){notify('请在 Android 应用中删除记录');return}
 try{const result=JSON.parse(task?native.deleteTask(id):native.delete(id));if(!result.ok){notify(result.error||'删除失败');return}closeSheet();closeSwipeRows();viewKey='';refresh();if(page==='stats')drawStats();if(recordPanelOpen&&(task?draft?.recognitionTaskId===id:draft?.id===id))cancelEditor(true);if(!task&&result.expiresAt)showUndo({id,expiresAt:result.expiresAt});else notify('已删除')}catch(_){notify('删除失败，请重试')}
}
$('delete-record').onclick=()=>requestDelete(draft?.recognitionTaskId||draft?.id,!!draft?.recognitionTaskId);
function showDataTools(){
 showSheet('账单与备份',`<button class="sheet-row" id="import-bills"><span><b>导入账单</b><small>通用 CSV / 钱迹模板 / 咔皮记账 Excel · 预览后导入</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="export-bills"><span><b>导出账单</b><small>CSV 表格 · 查看或迁移到其他记账应用</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="export-backup"><span><b>完整备份</b><small>ZIP · 账单、截图、商户图标及账户</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="restore-backup"><span><b>恢复备份</b><small>支持 ZIP 与旧版 JSON，保留已有编辑</small></span><span aria-hidden="true">›</span></button><button class="sheet-row" id="cloud-backup-entry"><span><b>云端备份</b><small>WebDAV / S3 兼容存储 · 手动备份与恢复</small></span><span aria-hidden="true">›</span></button>`);
 $('import-bills').onclick=()=>{closeSheet();native?.importBills?.()};
 $('export-bills').onclick=()=>showBillExport();
 $('export-backup').onclick=()=>{closeSheet();native?.backup('export')};
 $('restore-backup').onclick=()=>{closeSheet();native?.backup('restore')};
 $('cloud-backup-entry').onclick=()=>{closeSheet();refresh();setTimeout(showCloudBackup,120)};
}
function cloudSize(bytes){if(!bytes)return '大小未知';const units=['B','KB','MB','GB'];let value=bytes,index=0;while(value>=1024&&index<units.length-1){value/=1024;index++}return (index?value.toFixed(1):value)+' '+units[index]}
function cloudDate(at){if(!at)return '时间未知';const d=new Date(at);return `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')} ${String(d.getHours()).padStart(2,'0')}:${String(d.getMinutes()).padStart(2,'0')}`}
function cloudFilesHtml(files){
 if(!files||!files.length)return '<p class="sheet-copy">还没有云端备份。点「立即备份」上传第一份。</p>';
 return files.map(f=>`<div class="sheet-row cloud-file"><span><b>${escapeText(f.name)}</b><small>${cloudSize(f.size)} · ${cloudDate(f.modifiedAt)}</small></span><span class="cloud-file-actions"><button type="button" data-cloud-restore="${escapeText(f.name)}">恢复</button><button type="button" data-cloud-delete="${escapeText(f.name)}">删除</button></span></div>`).join('');
}
function showCloudBackup(type){
 const cb=cloudBackup||{},w=cb.webdav||{},s=cb.s3||{};
 const current=type||(cb.type==='S3'?'S3':'WEBDAV');
 const fields=current==='WEBDAV'?`
   <label>服务器地址<input id="cloud-url" value="${escapeText(w.url||'')}" placeholder="https://dav.example.com/remote.php/dav/files/me"/></label>
   <label>用户名<input id="cloud-user" value="${escapeText(w.username||'')}" autocomplete="username"/></label>
   <label>密码<input id="cloud-secret" type="${'pass'+'word'}" placeholder="${w.hasSecret?'已保存，留空不修改':'必填'}" autocomplete="${'current-'+'pass'+'word'}"/></label>
   <label>远端目录<input id="cloud-dir" value="${escapeText(w.remoteDir||'huayoupu')}"/></label>`:`
   <label>服务地址<input id="cloud-endpoint" value="${escapeText(s.endpoint||'')}" placeholder="https://s3.us-east-1.amazonaws.com"/></label>
   <label>区域<input id="cloud-region" value="${escapeText(s.region||'us-east-1')}"/></label>
   <label>存储桶<input id="cloud-bucket" value="${escapeText(s.bucket||'')}"/></label>
   <label>Access Key<input id="cloud-access" value="${escapeText(s.accessKey||'')}" autocomplete="username"/></label>
   <label>Secret Key<input id="cloud-secret" type="${'pass'+'word'}" placeholder="${s.hasSecret?'已保存，留空不修改':'必填'}" autocomplete="${'current-'+'pass'+'word'}"/></label>
   <label>目录前缀<input id="cloud-prefix" value="${escapeText(s.prefix||'huayoupu/')}"/></label>
   <label class="cloud-check"><input id="cloud-path-style" type="checkbox" ${s.pathStyle!==false?'checked':''}/> 路径风格（MinIO / R2 建议勾选）</label>`;
 const status=cb.busy?'处理中…':(cb.testResult||cb.message||'');
 showSheet('云端备份',`
  <p class="sheet-copy">备份包含账单、识别历史、截图、商户图标和账户。文件传输到你自己的存储，助手不会读取云端内容。</p>
  <fieldset class="cloud-type"><legend>存储类型</legend>
   <label><input type="radio" name="cloud-type" value="WEBDAV" ${current==='WEBDAV'?'checked':''}/> WebDAV</label>
   <label><input type="radio" name="cloud-type" value="S3" ${current==='S3'?'checked':''}/> S3 兼容</label>
  </fieldset>
  <div id="cloud-fields">${fields}</div>
  <p class="sheet-copy" id="cloud-status" role="status">${escapeText(status)}</p>
  <div class="sheet-actions"><button type="button" id="cloud-test">测试连接</button><button type="button" class="primary" id="cloud-save">保存</button><button type="button" id="cloud-run">立即备份</button><button type="button" id="cloud-list">刷新列表</button></div>
  <div id="cloud-files">${cloudFilesHtml(cb.files||[])}</div>`);
 document.querySelectorAll('input[name="cloud-type"]').forEach(input=>input.onchange=()=>showCloudBackup(input.value));
 $('cloud-save').onclick=()=>saveCloud(false);
 $('cloud-test').onclick=()=>saveCloud(true);
 $('cloud-run').onclick=()=>cloudAction('backup','');
 $('cloud-list').onclick=()=>cloudAction('list','');
 bindCloudFileActions();
}
function cloudFormPayload(){
 const type=document.querySelector('input[name="cloud-type"]:checked')?.value||'WEBDAV';
 if(type==='WEBDAV')return {type,url:$('cloud-url').value,username:$('cloud-user').value,remoteDir:$('cloud-dir').value,secret:$('cloud-secret').value};
 return {type,endpoint:$('cloud-endpoint').value,region:$('cloud-region').value,bucket:$('cloud-bucket').value,accessKey:$('cloud-access').value,prefix:$('cloud-prefix').value,pathStyle:$('cloud-path-style').checked,secret:$('cloud-secret').value};
}
function saveCloud(thenTest){
 if(!native?.saveCloudBackup){notify('请在 Android 应用中设置');return}
 const result=JSON.parse(native.saveCloudBackup(JSON.stringify(cloudFormPayload())));
 if(!result.ok){notify(result.error||'保存失败');return}
 if(thenTest){cloudAction('test','');return}
 refresh();notify('云备份设置已保存');showCloudBackup();
}
function cloudAction(action,name){
 if(!native?.cloudBackupAction){notify('请在 Android 应用中操作');return}
 const result=JSON.parse(native.cloudBackupAction(action,name));
 if(!result.ok){notify(result.error||'操作失败');return}
 refresh();showCloudBackup();setTimeout(pollCloud,400);
}
function pollCloud(){
 if(!document.getElementById('cloud-status'))return;
 refresh();
 const cb=cloudBackup||{},status=$('cloud-status'),files=$('cloud-files');
 if(status)status.textContent=cb.busy?'处理中…':(cb.testResult||cb.message||'');
 if(files){files.innerHTML=cloudFilesHtml(cb.files||[]);bindCloudFileActions()}
 if(cb.busy||cb.testing)setTimeout(pollCloud,700);
}
function bindCloudFileActions(){
 document.querySelectorAll('[data-cloud-restore]').forEach(button=>button.onclick=()=>confirmCloudRestore(button.dataset.cloudRestore));
 document.querySelectorAll('[data-cloud-delete]').forEach(button=>button.onclick=()=>confirmCloudDelete(button.dataset.cloudDelete));
}
function confirmCloudRestore(name){
 showSheet('从云端恢复？',`<p class="sheet-copy">将下载并合并 ${escapeText(name)} 中的账单、账户、分类和识别截图。已有账单不会覆盖；采集保持暂停，系统授权需要重新确认。</p><div class="sheet-actions"><button type="button" onclick="showCloudBackup()">取消</button><button type="button" class="primary" id="cloud-restore-confirm">恢复</button></div>`);
 $('cloud-restore-confirm').onclick=()=>cloudAction('restore',name);
}
function confirmCloudDelete(name){
 showSheet('删除云端备份？',`<p class="sheet-copy">将从你的存储中删除 ${escapeText(name)}，本机账本不受影响。</p><div class="sheet-actions"><button type="button" onclick="showCloudBackup()">取消</button><button type="button" class="danger" id="cloud-delete-confirm">删除</button></div>`);
 $('cloud-delete-confirm').onclick=()=>cloudAction('delete',name);
}
function showBillExport(initial={}){
 const now=new Date(),today=`${now.getFullYear()}-${String(now.getMonth()+1).padStart(2,'0')}-${String(now.getDate()).padStart(2,'0')}`,monthStart=`${now.getFullYear()}-${String(now.getMonth()+1).padStart(2,'0')}-01`,from=initial.from||monthStart,through=initial.through||today,mode=initial.mode==='range'?'range':'all';
 showSheet('导出账单',`<fieldset class="export-mode"><legend>导出范围</legend><label><input type="radio" name="export-scope-mode" value="all" ${mode==='all'?'checked':''}/>全部账单</label><label><input type="radio" name="export-scope-mode" value="range" ${mode==='range'?'checked':''}/>按时间筛选</label></fieldset><div id="export-range-fields" hidden><label>开始日期<input id="export-from" type="date" value="${escapeText(from)}"/></label><label>结束日期<input id="export-through" type="date" value="${escapeText(through)}"/></label></div><p class="sheet-copy export-scope"></p><fieldset class="export-formats"><legend>选择格式</legend><label class="export-format"><input type="radio" name="export-format" value="general" checked/><span><b>通用账单 CSV</b><small>保留商户、订单号、备注及退款金额</small></span></label><label class="export-format"><input type="radio" name="export-format" value="qianji"/><span><b>钱迹导入模板</b><small>按钱迹官方模板整理，商户保留在备注</small></span></label></fieldset><p class="sheet-copy export-hint">可用 Excel / WPS 打开。金额为最终入账金额；截图请使用完整备份保存。</p><div class="sheet-actions"><button type="button" id="export-return">返回</button><button type="button" class="primary" id="export-start">继续</button></div>`);
 $('export-return').onclick=showDataTools;
 const formatChoices=document.querySelectorAll('input[name="export-format"]'),scopeChoices=document.querySelectorAll('input[name="export-scope-mode"]');
 const syncFormat=()=>formatChoices.forEach(input=>input.closest('.export-format').classList.toggle('is-selected',input.checked));
 const syncScope=()=>{const ranged=document.querySelector('input[name="export-scope-mode"]:checked').value==='range',filtered=ranged&&document.querySelector('input[name="export-format"]:checked').value==='general';$('export-range-fields').hidden=!filtered;$('export-start').textContent=document.querySelector('input[name="export-format"]:checked').value==='general'?'查看导出内容':'选择保存位置';document.querySelector('.export-scope').textContent=filtered?`按账单发生日期筛选 · ${$('export-from').value} 至 ${$('export-through').value}`:'通用 CSV 将导出全部已入账收支；钱迹模板保持原有导出范围';};
 formatChoices.forEach(input=>input.addEventListener('change',()=>{syncFormat();syncScope()}));scopeChoices.forEach(input=>input.addEventListener('change',syncScope));$('export-from').onchange=syncScope;$('export-through').onchange=syncScope;syncFormat();syncScope();
 $('export-start').onclick=()=>{
  const format=document.querySelector('input[name="export-format"]:checked').value,selectedMode=document.querySelector('input[name="export-scope-mode"]:checked').value;
  if(format==='qianji'){if(!native?.exportBills){notify('请在 Android 应用中导出');return}closeSheet();native.exportBills(format);return}
  const selectedFrom=selectedMode==='range' ? $('export-from').value : '',selectedThrough=selectedMode==='range' ? $('export-through').value : '';
  if(selectedMode==='range'&&(!selectedFrom||!selectedThrough||selectedFrom>selectedThrough)){notify('开始日期不能晚于结束日期');return}
  if(!native?.prepareCsvExport){notify('请在 Android 应用中导出');return}
  $('export-start').disabled=true;$('export-start').textContent='正在检查';LedgerExport.prepare(selectedMode,selectedFrom,selectedThrough);
 };
}
$('backup').onclick=showDataTools;
document.querySelectorAll('[data-payment-default-category]').forEach(select=>select.onchange=()=>{
 if(!native?.setPaymentDefaultCategory){notify('请在 Android 应用中设置默认类别');drawSettings();return}
 try{const result=JSON.parse(native.setPaymentDefaultCategory(select.dataset.paymentDefaultCategory,select.value));if(!result.ok)throw Error(result.error);refresh()}catch(e){notify(e.message||'无法保存默认类别');drawSettings()}
});
document.querySelectorAll('[data-payment-app]').forEach(button=>button.onclick=()=>{if(!native?.setPaymentApplication){notify('请在 Android 应用中设置支付自动识别');return}native.setPaymentApplication(button.dataset.paymentApp,button.getAttribute('aria-checked')!=='true');});
$('vision-ai-entry').onclick=()=>go('vision-ai');
$('vision-ai-back').onclick=()=>go('settings');
$('merchant-profiles-entry').onclick=()=>go('merchant-profiles');
$('merchant-profiles-back').onclick=()=>go('settings');
$('vision-ai-provider').onchange=()=>{const provider=(visionAi?.providers||[]).find(p=>p.id===$('vision-ai-provider').value);if(provider){$('vision-ai-base-url').value=provider.baseUrl;$('vision-ai-model').value=provider.model}};
$('vision-ai-toggle').onclick=()=>{const next=$('vision-ai-toggle').getAttribute('aria-checked')!=='true';if(next&&!$('vision-ai-consent').checked){notify('请先勾选截图上传说明');return}$('vision-ai-toggle').setAttribute('aria-checked',String(next))};
$('vision-ai-capability').onclick=()=>{const next=$('vision-ai-capability').getAttribute('aria-checked')!=='true';$('vision-ai-capability').setAttribute('aria-checked',String(next))};
$('vision-ai-save').onclick=()=>{if(!native?.saveVisionAi){notify('请在 Android 应用中设置');return}try{const result=JSON.parse(native.saveVisionAi(JSON.stringify({enabled:$('vision-ai-toggle').getAttribute('aria-checked')==='true',consent:$('vision-ai-consent').checked,provider:$('vision-ai-provider').value,baseUrl:$('vision-ai-base-url').value,model:$('vision-ai-model').value,retries:Number($('vision-ai-retries').value),apiKey:$('vision-ai-api-key').value,visionEnabled:$('vision-ai-capability').getAttribute('aria-checked')==='true'})));notify(result.ok?'已保存':(result.error||'保存失败'));if(result.ok){visionFormLoaded=false;viewKey='';refresh()}}catch(_){notify('保存失败，请重试')}};
$('vision-ai-test').onclick=()=>{if(!native?.testVisionAi){notify('请在 Android 应用中测试');return}native.testVisionAi();notify('正在测试连接…')};
document.querySelectorAll('[data-channel-info]').forEach(b=>b.onclick=()=>{const key=b.dataset.channelInfo,state=channels[key]||{};if(key==='ocr'&&state.enabled&&captureHealth.enabled&&!captureHealth.ready&&native?.repairCapture){native.repairCapture();return}if(key==='ocr'&&state.enabled&&native?.shakeStatus){native.shakeStatus();return}if(!state.enabled&&state.permitted)revokeChannel(key);else setChannel(key,!state.enabled)});
document.querySelector('.scanner').onkeydown=e=>{if(e.key==='Enter'||e.key===' '){e.preventDefault();viewOrPickImage()}};
function showCsvExportPreview(result){
 const scope=result.mode==='all'?'全部已入账账单':`${result.from} 至 ${result.through}`;
 const fields=['时间','分类','类型','金额','币种','商户','备注','账单UID','交易订单号','识别来源','来源应用','录入时间','时间来源','原付款金额','已退款金额','退款渠道','退款模式','退款单号','账单状态','标签','需要报销'];
 showSheet('确认导出',`<p class="sheet-copy">范围：${escapeText(scope)}<br/>账单数量：${result.count} 笔</p><p class="sheet-copy">将导出的字段（与 CSV 表头一致）：<br/>${fields.map(escapeText).join(' · ')}</p><div class="sheet-actions"><button type="button" id="export-preview-cancel">取消</button><button type="button" class="primary" id="export-preview-save">选择保存位置</button></div>`);
 $('export-preview-cancel').onclick=()=>showBillExport({mode:result.mode,from:result.from,through:result.through});$('export-preview-save').onclick=()=>{if(!native?.exportPreparedCsv){notify('请在 Android 应用中导出');return}closeSheet();native.exportPreparedCsv(result.token)};
}
window.showCsvExportPreview=showCsvExportPreview;
function exportError(value){let detail=typeof value==='string'?{message:value}:value||{};if(typeof value==='string'){try{detail=JSON.parse(value)}catch(_){}}const initial={mode:detail.mode,from:detail.from,through:detail.through};showBillExport(initial);notify(detail.message||'账单导出失败')}
document.querySelectorAll('i').forEach(i=>i.setAttribute('aria-hidden','true'));

// The second reference adds dedicated manual entry, statistics and local asset accounts.
let manualType='expense',manualCategory='餐饮',statsType='expense',assetsHidden=false,statsReimbursement='';

// 统计图表色板：浅色用柔和马卡龙；深色下必须压暗降饱和，否则亮蓝紫在深底上像荧光色块。
const CHART_COLORS_LIGHT=['#48b99c','#87baff','#a6d0ff','#a8e4d6','#c5b9ff','#d9deeb'];
const CHART_COLORS_DARK=['#3f9e86','#5a87c9','#6f9ccf','#5fa892','#8174b8','#8b93a5'];
let chartColors=CHART_COLORS_LIGHT;
let expandedCategory='';
function categoryGroups(type){return categoryTree[type]||[]}
function categoryLabel(path,direction){
 const type=direction==='INCOME'||direction==='income'?'income':'expense';
 const labels=categoryNames[type]||{},value=String(path||''),parent=value.split('/')[0];
 // 分类值仍用于保存、筛选和选择状态，只有可见文字使用改名后的值。
 const name=key=>Object.prototype.hasOwnProperty.call(labels,key)?labels[key]:'';
 const top=name(parent)||parent;
 return parent===value?top:`${top}/${name(value)||value.slice(parent.length+1)}`;
}
function customTop(type){return (customCategories[type]||[]).filter(c=>!c.parent)}
function customChildren(type,parent){return (customCategories[type]||[]).filter(c=>c.parent===parent)}
function categoryValue(parent,child){return child?`${parent}/${child}`:parent}
function beginManual(reset=true){
 if(manualOpen)return;if(manualClosing)closeManual(false);closeSheet(false);if(recordPanelOpen)closeRecordPanel(false);
 if(reset){manualType='expense';manualCategory='餐饮';expandedCategory='';$('manual-form').reset();$('manual-note-count').textContent='0/500'}drawCategories();
 manualReturnControl=lastControl;manualAnchor=clickOrigin()||capsuleBounds();manualHome=document.createComment('manual-home');$('manual').before(manualHome);$('manual-panel').querySelector('.manual-panel-content').append($('manual'));
 RecordExperience.manualFields(reset);manualOpen=true;$('manual-panel').hidden=false;$('manual-shade').hidden=false;PanelFocus.activate($('manual-panel'),manualReturnControl);
 FluidMotion.run($('manual-panel'),manualAnchor,false,()=>{$('manual-panel').focus({preventScroll:true})},$('manual-shade'));remember();
}
function closeManual(animate=true){
 if(!manualOpen&&!manualClosing)return;manualOpen=false;manualClosing=true;
 const finish=()=>{FluidMotion.stop($('manual-panel'));$('manual-panel').hidden=true;$('manual-shade').hidden=true;if(manualHome){manualHome.replaceWith($('manual'));manualHome=null}manualClosing=false;PanelFocus.release($('manual-panel'));remember()};
 if(animate)FluidMotion.run($('manual-panel'),manualAnchor,true,finish,$('manual-shade'));else finish();
}
$('manual-shade').onclick=()=>closeManual();
$('manual').querySelector('.back').onclick=()=>manualOpen?closeManual():go('ledger');
function clearManualAmount(){$('manual-amount').value='';remember()}
function manualKey(key){const input=$('manual-amount');input.value=AmountExpression.append(input.value,key);remember()}

function drawCategories(){
 // 点一级即可入账，展开仅用于继续细分，不要求额外确认一级。
 $('manual').classList.toggle('category-expanded',!!expandedCategory);
 const type=manualType,groups=categoryGroups(type);
 const tops=[...groups,...customTop(type).filter(c=>!groups.some(g=>g.name===c.name)).map(c=>({name:c.name,icon:'tag',children:[]}))];
 const kidsOf=g=>[...new Set([...g.children,...customChildren(type,g.name).map(c=>c.name)])];
 const [parent,child]=String(manualCategory||'').split('/'), selected=tops.find(g=>g.name===parent);
 if(!selected)manualCategory=tops[0]?.name||'';
 else if(child&&!kidsOf(selected).includes(child))manualCategory=parent;
 const selectedParent=manualCategory.split('/')[0];
 if(expandedCategory&&!tops.some(g=>g.name===expandedCategory))expandedCategory='';
 const topButton=g=>{
  const open=expandedCategory===g.name,kids=kidsOf(g);
  return `<button type="button" class="category-choice ${selectedParent===g.name?'active':''}" data-category-parent="${escapeText(g.name)}" aria-pressed="${selectedParent===g.name}" aria-expanded="${open}"><span><i class="fa-solid fa-${customCategoryIcon(g.name,type)||g.icon||'tag'}" aria-hidden="true"></i></span>${escapeText(categoryLabel(g.name,type))}${kids.length?`<em class="category-more" aria-hidden="true">${open?'▴':'▾'}</em>`:''}</button>`;
 };
 const openGroup=tops.find(g=>g.name===expandedCategory&&kidsOf(g).length);
 const children=openGroup?`<div class="category-children" role="group" aria-label="${escapeText(categoryLabel(openGroup.name,type))}二级分类">${kidsOf(openGroup).map(name=>{const value=categoryValue(openGroup.name,name),icon=iconForCategory(value,type);return `<button type="button" class="category-choice category-child ${manualCategory===value?'active':''}" data-category="${escapeText(value)}" aria-pressed="${manualCategory===value}"><i class="fa-solid fa-${icon||'tag'}" aria-hidden="true"></i><span>${escapeText(categoryLabel(value,type).split('/')[1])}</span></button>`}).join('')}</div>`:'';
 // 二级插在父级所在整行之后，不拆散同一行的其他一级；滚动仅发生在分类区。
 const grid=$('category-grid'),columns=getComputedStyle(grid).gridTemplateColumns.split(' ').length||4;
 const rowEnd=openGroup?Math.min(tops.length,Math.ceil((tops.indexOf(openGroup)+1)/columns)*columns)-1:-1;
 grid.innerHTML=tops.map((g,index)=>topButton(g)+(index===rowEnd?children:'')).join('');
 $('category-grid').querySelectorAll('[data-category-parent]').forEach(b=>b.onclick=()=>{
  const name=b.dataset.categoryParent,group=tops.find(t=>t.name===name);
  // 和卡皮一致：点一级直接记为一级，同时展开二级供进一步细分；再点同一级收起。
  manualCategory=name;
  expandedCategory=!kidsOf(group).length||expandedCategory===name?'':name;
  drawCategories();
  // 直接调整内部滚动位置，避免 scrollIntoView 连带移动整个记账面板。
  const parent=grid.querySelector('[aria-expanded="true"]');
  grid.scrollTop=parent?grid.scrollTop+parent.getBoundingClientRect().top-grid.getBoundingClientRect().top:0;
  remember()
 });
 $('category-grid').querySelectorAll('[data-category]').forEach(b=>b.onclick=()=>{manualCategory=b.dataset.category;expandedCategory='';drawCategories();grid.scrollTop=0;remember()});
 document.querySelectorAll('#manual-type button').forEach(b=>b.classList.toggle('active',b.dataset.type===manualType));
}
document.querySelectorAll('#manual-type button').forEach(b=>b.onclick=()=>{manualType=b.dataset.type;manualCategory=manualType==='income'?'工作收入':'餐饮';expandedCategory='';drawCategories();remember()});
$('manual-form').oninput=()=>{$('manual-note-count').textContent=$('manual-note').value.length+'/500';remember()};
$('manual-form').onsubmit=e=>{e.preventDefault();const amount=AmountExpression.evaluate($('manual-amount').value);if(amount==null){notify('请输入大于零、最多两位小数的金额');$('manual-amount').focus();return}if(!native){notify('请在 Android 应用中保存账单');return}const result=JSON.parse(native.save(JSON.stringify({id:0,amount:String(amount),direction:manualType==='income'?'INCOME':'EXPENSE',merchant:manualCategory,category:manualCategory,...RecordExperience.manualValues(),note:$('manual-note').value,confirmDuplicate:false})));if(!result.ok){notify(result.error||'保存失败');return}month=localMonth(RecordExperience.manualValues().occurredAt);filter=manualType;$('manual-form').reset();refresh();go('ledger');notify('保存成功')};
function openCategoryManager(type='expense',fromManual=false){
 const content=$('sheet-content'),expanded=new Set();
 function draw(restore=''){
  const scroll=$('category-manager')?content.scrollTop:0;
  const groups=categoryGroups(type);
  const all=[...groups,...customTop(type).filter(c=>!groups.some(g=>g.name===c.name)).map(c=>({name:c.name,children:[],custom:true}))];
  const row=(path,built,hasChildren=false)=>{
   const label=categoryLabel(path,type).split('/').pop(),icon=iconForCategory(path,type)||'tag',open=expanded.has(path);
   const caption=`<i class="fa-solid fa-${icon}" aria-hidden="true"></i><span>${escapeText(label)}</span>`;
   const toggle=hasChildren?`<button type="button" class="sheet-row-label" data-category-expand="${escapeText(path)}" aria-expanded="${open}">${caption}<i class="fa-solid fa-chevron-${open?'up':'down'}" aria-hidden="true"></i></button>`:`<span class="sheet-row-label">${caption}</span>`;
   return `<div class="sheet-row category-manager-row">${toggle}<button type="button" data-category-edit="${escapeText(path)}" data-built="${built}" aria-label="编辑${escapeText(label)}">编辑</button></div>`;
  };
  showSheet('分类管理',`<div id="category-manager"><div class="direction-choices" role="group" aria-label="收支类型">${[['expense','支出'],['income','收入']].map(([value,label])=>`<button type="button" data-category-type="${value}" class="${type===value?'active':''}" aria-pressed="${type===value}">${label}</button>`).join('')}</div>
   <div class="category-manager-tools"><button type="button" id="category-create"><i class="fa-solid fa-plus" aria-hidden="true"></i> 新增分类</button></div>`+
   all.map(group=>{
    const children=[...group.children.map(name=>[name,true]),...customChildren(type,group.name).filter(c=>!group.children.includes(c.name)).map(c=>[c.name,false])];
    return row(group.name,!group.custom,children.length>0)+(expanded.has(group.name)?`<div class="category-manager-children">${children.map(([name,built])=>row(categoryValue(group.name,name),built)).join('')}</div>`:'');
   }).join('')+'</div>');
  content.scrollTop=scroll;
  content.querySelectorAll('[data-category-type]').forEach(button=>button.onclick=()=>{
   if(type===button.dataset.categoryType)return;
   type=button.dataset.categoryType;expanded.clear();draw();content.scrollTop=0;
   content.querySelector('[aria-pressed="true"]')?.focus({preventScroll:true});
  });
  content.querySelectorAll('[data-category-expand]').forEach(button=>button.onclick=()=>{
   const path=button.dataset.categoryExpand;
   if(expanded.has(path))expanded.delete(path);else expanded.add(path);
   draw(path);
  });
  content.querySelectorAll('[data-category-edit]').forEach(button=>button.onclick=()=>editCategory(button.dataset.categoryEdit,button.dataset.built==='true',all));
  $('category-create').onclick=()=>editCategory('',false,all);
  if(restore)[...content.querySelectorAll('[data-category-expand],[data-category-edit]')].find(b=>(b.dataset.categoryExpand||b.dataset.categoryEdit)===restore)?.focus({preventScroll:true});
 }
 function editCategory(path,built,groups){
  const creating=!path,canDelete=!creating&&!built;
  const label=categoryLabel(path,type),name=label.split('/').pop();
  const scroll=content.scrollTop,back=()=>{draw(path);content.scrollTop=scroll};
  const nameField=creating||built?`<label class="sheet-copy" for="new-category-name">分类名称</label><input class="month-input" id="new-category-name" maxlength="40" required placeholder="输入分类名称" value="${escapeText(name)}"/>`:'';
  const parentField=creating?`<label class="sheet-copy" for="new-category-parent">归属</label><select class="month-input" id="new-category-parent"><option value="">作为一级分类</option>${groups.map(g=>`<option value="${escapeText(g.name)}">${escapeText(categoryLabel(g.name,type))} 下</option>`).join('')}</select>`:'';
  let selectedIcon=customCategoryIcon(path,type);
  const defaultIcon=defaultCategoryIcon(path,type)||'tag';
  const iconField=creating?'':`<fieldset class="category-icon-picker"><legend>分类图标</legend><div class="category-icon-grid">${[{id:'',label:'默认'},...categoryIconChoices].map(({id,label})=>`<button type="button" data-icon-choice="${escapeText(id)}" aria-label="${escapeText(label)}" aria-pressed="${selectedIcon===id}"><i class="fa-solid fa-${escapeText(id||defaultIcon)}" aria-hidden="true"></i>${id?'':'<span>默认</span>'}</button>`).join('')}</div></fieldset>`;
  const actions=(primary,backLabel='返回')=>`<p id="category-error" class="recognition-error" role="status"></p><div class="sheet-actions"><button type="button" id="category-editor-back">${backLabel}</button><button class="primary" id="save-category" type="submit">${primary}</button></div>`;
  function save(action,done=back){
   const error=message=>{$('category-error').textContent=message};
   if(!native){error('请在 Android 应用中管理分类');return}
   const result=JSON.parse(action());
   if(!result.ok){error(result.error||'分类保存失败');return}
   refresh();done();
   if(fromManual){drawCategories();remember()}
  }
  function drawEditor(){
   showSheet(creating?'新增分类':`编辑 · ${label}`,`<form id="category-editor">${nameField}${parentField}${iconField}${canDelete?'<button type="button" id="category-delete">删除分类</button>':''}${actions('保存')}</form>`);
   $('category-editor-back').onclick=back;
   if(creating)$('new-category-name').focus();
   const choices=content.querySelectorAll('[data-icon-choice]');
   choices.forEach(button=>{
    button.setAttribute('aria-pressed',String(button.dataset.iconChoice===selectedIcon));
    button.onclick=()=>{
     selectedIcon=button.dataset.iconChoice;
     choices.forEach(choice=>choice.setAttribute('aria-pressed',String(choice===button)));
    };
   });
   if(canDelete)$('category-delete').onclick=()=>{
    showSheet('删除分类',`<form id="category-editor"><p class="sheet-copy">「${escapeText(label)}」会从选择器移除，已有账单保留原分类。</p>${actions('删除分类','取消')}</form>`);
    $('category-editor-back').onclick=drawEditor;
    $('category-editor').onsubmit=event=>{
     event.preventDefault();
     const [top,child]=path.split('/');
     save(()=>native.deleteCategory(child||top,type,child?top:''));
    };
   };
   $('category-editor').onsubmit=event=>{
    event.preventDefault();
    const input=$('new-category-name')?.value.trim()||'';
    if((creating||built)&&!input){$('category-error').textContent='请输入分类名称';return}
    if(!creating){save(()=>native.editCategory(path,type,input===name?'':input,selectedIcon));return}
    const selectedParent=$('new-category-parent').value;
    save(()=>native.addCategory(input,type,selectedParent),()=>{
     if(fromManual&&type===manualType){manualCategory=categoryValue(selectedParent||input,selectedParent&&input);expandedCategory=selectedParent}
     if(selectedParent)expanded.add(selectedParent);
     back();
    });
   };
  }
  drawEditor();
 }
 draw();
}
$('category-management-entry').onclick=()=>openCategoryManager();
$('manage-category').onclick=()=>openCategoryManager(manualType,true);
const categoryAliases=[
 [/停车|泊车/,'square-parking'],[/高速|路桥|过路|通行/,'road'],[/母婴|亲子|育儿|奶粉|宝宝/,'baby'],[/宠物/,'paw'],
 [/咖啡|茶饮|奶茶/,'mug-saucer'],[/餐|美食|饮食|食品|外卖|零食|吃饭/,'utensils'],[/交通|打车|公交|地铁|出行|车费/,'bus'],
 [/汽车|加油|充电|养车/,'car'],[/购物|网购|数码|电器|淘宝|拼多多/,'bag-shopping'],[/日用|生活用品|超市/,'basket-shopping'],
 [/服饰|衣|鞋|包|配饰/,'shirt'],[/医疗|药|健康|看病/,'briefcase-medical'],[/教育|学习|培训|书/,'graduation-cap'],
 [/居住|住房|房租|物业|家居/,'house'],[/生活缴费|水电|燃气|电费/,'bolt'],[/通讯|通信|话费|网络/,'phone'],[/娱乐|游戏|电影/,'gamepad'],
 [/运动|健身/,'dumbbell'],[/旅行|旅游|酒店/,'suitcase'],[/美容|护肤|美妆/,'spa'],[/红包/,'envelope'],
 [/人情|礼物|礼品|赠/,'gift'],[/转账/,'money-bill-transfer'],[/工资|薪资/,'wallet'],[/奖金|奖励/,'award'],[/退款|退货/,'rotate-left'],
 [/投资|理财|利息/,'chart-line'],[/办公|工作/,'briefcase']
];
// 二级别名单独成表并优先于一级规则，避免“零食”先被一级的“餐”命中。
const childAliases=[
 [/奶茶/,'mug-saucer'],[/咖啡/,'mug-hot'],[/火锅/,'fire-burner'],[/烧烤/,'fire'],[/甜品|蛋糕/,'ice-cream'],[/零食/,'cookie-bite'],
 [/水果/,'apple-whole'],[/食材|买菜/,'carrot'],[/饮品/,'bottle-water'],[/用餐|吃饭/,'utensils'],
 [/房租/,'house'],[/物业/,'building'],[/水电|燃气/,'bolt'],[/话费|网费/,'phone'],[/装修/,'paint-roller'],[/维修/,'screwdriver-wrench'],
 [/健身/,'dumbbell'],[/电影|演出/,'film'],[/游戏/,'gamepad'],[/会员/,'play'],[/旅游|度假/,'suitcase'],
 [/看病|治疗/,'stethoscope'],[/药品|药/,'pills'],[/牙科/,'tooth'],[/医美/,'spa'],[/体检|疫苗/,'syringe'],[/保健/,'heart-pulse'],
 [/学费/,'graduation-cap'],[/培训/,'chalkboard-user'],[/课程/,'book-open'],[/图书/,'book'],[/文具/,'pen-ruler'],[/软件/,'laptop'],
 [/宠物食品/,'bone'],[/宠物用品/,'basket-shopping'],[/宠物医疗/,'briefcase-medical'],[/宠物服务/,'scissors'],
 [/婴幼儿食品/,'bottle-water'],[/母婴用品/,'baby'],[/母婴服务/,'hand-holding-heart'],
 [/红包/,'envelope'],[/送礼/,'gift'],[/请客/,'utensils'],[/公益|捐赠/,'hand-holding-heart'],
 [/保险|险/,'shield-halved'],[/停车|过路/,'square-parking'],[/加油|充电/,'charging-station'],[/保养/,'wrench'],[/打车|租车/,'taxi'],
 [/公共交通/,'bus'],[/骑行/,'bicycle'],[/城际/,'train'],[/数码/,'mobile-screen'],[/家电/,'plug'],[/服饰/,'shirt'],[/美妆|护肤/,'spa'],
 [/快递|运费/,'truck-fast'],[/烟草/,'smoking'],[/个护/,'scissors'],
 [/工资/,'wallet'],[/奖金/,'award'],[/津贴|补贴/,'hand-holding-dollar'],[/加班/,'clock'],[/兼职|副业/,'person-digging'],[/稿酬|劳务/,'pen-nib'],
 [/销售/,'store'],[/服务收入/,'handshake'],[/利息/,'piggy-bank'],[/理财收益/,'chart-line'],[/股息|分红/,'coins'],
 [/礼金/,'envelope'],[/赠与/,'gift'],[/租金/,'house'],[/出售/,'tag'],[/意外/,'wand-magic-sparkles'],[/报销/,'receipt']
];
// 覆盖只匹配同一收支方向的完整路径，一级与二级互不影响。
function customCategoryIcon(path,direction){
 const type=direction==='INCOME'||direction==='income'?'income':'expense',icons=categoryIcons[type]||{};
 return Object.prototype.hasOwnProperty.call(icons,path)?icons[path]:'';
}
function iconForCategory(path,direction){return customCategoryIcon(path,direction)||defaultCategoryIcon(path,direction)}
function defaultCategoryIcon(name,direction){const value=String(name||'其他').trim(),parts=value.split(/\s*[/／]\s*/),parent=parts[0],child=parts[1]||'';const groups=direction?categoryGroups(direction==='INCOME'||direction==='income'?'income':'expense'):[...categoryGroups('expense'),...categoryGroups('income')];const built=groups.find(c=>c.name===parent);const childIcon=child&&childAliases.find(([pattern])=>pattern.test(child))?.[1];return childIcon||built?.icon||categoryAliases.find(([pattern])=>pattern.test(parent))?.[1]||categoryAliases.find(([pattern])=>pattern.test(value))?.[1]||''}
function categoryBadge(name,direction){const icon=iconForCategory(name,direction),key=icon||String(name||'其他'),tone=Array.from(key).reduce((sum,c)=>sum+c.codePointAt(0),0)%5;return `<span class="circle category-icon category-tone-${tone}">${icon?`<i class="fa-solid fa-${icon}" aria-hidden="true"></i>`:`<span class="category-initial" aria-hidden="true">${escapeText(Array.from(String(name||'其他'))[0])}</span>`}</span>`}

function categoryTotals(list){const groups={};list.forEach(r=>groups[r.category]=(groups[r.category]||0)+statisticalAmount(r));return Object.entries(groups).sort((a,b)=>b[1]-a[1]).map(([name,amount])=>({name,amount}))}
function drawStats(){drawPeriodStats()}
StatisticsPeriod.bind();
document.querySelectorAll('#stats-reimbursement button').forEach(button=>button.onclick=()=>{statsReimbursement=button.dataset.reimbursement;$('stats-reimbursement').open=false;drawStats();remember();$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})});
$('stats-reimbursement').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();e.stopPropagation();$('stats-reimbursement').open=false;$('stats-reimbursement').querySelector('summary').focus({preventScroll:true})}};
document.addEventListener('click',e=>{if(!e.target.closest('#stats-reimbursement'))$('stats-reimbursement').open=false});
document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(button=>button.onclick=()=>{document.querySelectorAll('#bill-reimbursement-editor [data-reimbursement]').forEach(item=>item.setAttribute('aria-pressed',String(item===button)));document.getElementById('bill-reimbursement-editor').dispatchEvent(new Event('input',{bubbles:true}));remember()});
const accountStyles={bank:['credit-card','#fa5469','#ffe8eb'],alipay:['alipay','#fff','#2199ff'],wechat:['weixin','#fff','#22cc86'],cash:['wallet','#fa6b32','#ffeadf'],custom:['wallet','#2488ed','#e6f1ff']};
function accountBank(kind){return bankOptions.find(bank=>bank.kind===kind)}
function accountSymbol(kind){
 const bank=accountBank(kind);if(bank)return `<img class="account-bank-logo" src="${escapeText(bank.icon)}" alt="" width="36" height="36"/>`;
 if(kind==='wechat'||kind==='alipay')return `<img class="account-bank-logo" src="payment-brands/${kind==='alipay'?'alipay-square':kind}.png" alt="" width="36" height="36"/>`;
 const [icon,color,bg]=accountStyles[kind]||accountStyles.custom;
 return `<i class="fa-solid fa-${icon}" style="color:${color}" aria-hidden="true"></i>`;
}
function accountDefaultRoles(account){return [account.isDefault?'通用默认':'',account.isWechatDefault?'微信默认':'',account.isAlipayDefault?'支付宝默认':''].filter(Boolean)}
function drawAssets(){AccountExperience.assets()}
$('hide-assets').onclick=()=>{assetsHidden=!assetsHidden;drawAssets();remember()};
$('add-account').onclick=()=>editAccount();
function editAccount(id=0){AccountExperience.edit(id)}

function applySearch(){clearTimeout(searchTimer);query=$('ledger-search').value.slice(0,200);viewLimit=200;refresh()}
/** 助手卡片跳到账单列表：按卡片的月份、方向和关键词落到同一批账单。 */
function openLedgerFiltered(options={}){
 const targetMonth=String(options.month||'');
 // 账单列表按单月筛选，卡片跨月时落在起始月；原区间仍显示在卡片条件里。
 if(/^\d{4}-\d{2}$/.test(targetMonth))month=targetMonth;
 const wanted=String(options.direction||'').toUpperCase();
 if(wanted==='INCOME'||wanted==='EXPENSE')filter=wanted==='INCOME'?'income':'expense';
 query=String(options.query||'').slice(0,200);
 searching=!!query;
 // 直接摆好搜索条状态，不走 setSearchOpen，避免跳转时弹键盘抢焦点。
 const header=$('search-toggle').closest('header');
 header.classList.toggle('is-searching',searching);$('ledger-search-form').hidden=!searching;
 $('search-toggle').setAttribute('aria-expanded',String(searching));
 $('ledger-search').value=query;$('search-clear').hidden=!query;
 go('ledger');
 viewLimit=200;refresh();remember();
}
function setSearchOpen(open,returnFocus=true){
 clearTimeout(searchTimer);searching=open;
 const header=$('search-toggle').closest('header');
 header.classList.toggle('is-searching',open);$('ledger-search-form').hidden=!open;
 $('search-toggle').setAttribute('aria-expanded',String(open));
 if(open){$('ledger-search').focus();return}
 $('ledger-search').blur();$('ledger-search').value='';$('search-clear').hidden=true;
 query='';viewLimit=200;refresh();
 if(returnFocus)$('search-toggle').focus({preventScroll:true});
}
$('search-toggle').onclick=()=>setSearchOpen(true);
$('search-cancel').onclick=()=>setSearchOpen(false);
$('search-clear').onclick=()=>{$('ledger-search').value='';$('search-clear').hidden=true;applySearch();$('ledger-search').focus()};
$('ledger-search').oninput=()=>{$('search-clear').hidden=!$('ledger-search').value;clearTimeout(searchTimer);searchTimer=setTimeout(applySearch,180)};
$('ledger-search-form').onsubmit=e=>{e.preventDefault();applySearch();$('ledger-search').blur()};
$('ledger-search-form').onkeydown=e=>{if(e.key==='Escape'){e.preventDefault();setSearchOpen(false)}};
refresh();drawCategories();drawStats();drawAssets();RecordExperience.init();AccountExperience.init();
const summaryCard=document.querySelector('#ledger .balance');if(summaryCard){summaryCard.setAttribute('role','button');summaryCard.tabIndex=0;summaryCard.onclick=e=>{if(!e.target.closest('button')){lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}};summaryCard.onkeydown=e=>{if((e.key==='Enter'||e.key===' ')&&e.target===summaryCard){e.preventDefault();lastControl=summaryCard;lastControlAt=Date.now();showTrendDetails()}}}

$('record-shade').onclick=()=>cancelEditor();

BillLabels.bind();
