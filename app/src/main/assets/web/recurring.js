/** 周期记账：列表、表单与开关。补记由原生在启动和保存时执行，这里只负责展示与编辑。 */
const RecurringUI = (() => {
 const WEEKDAYS=['周日','周一','周二','周三','周四','周五','周六'];
 let rules=[];

 /** 把规则翻译成一句人话，列表和提示共用。 */
 function describe(rule){
  const every=rule.intervalCount>1?`每 ${rule.intervalCount} `:'每';
  if(rule.frequency==='DAILY')return `${every}天`;
  if(rule.frequency==='WEEKLY')return `${every}周 ${WEEKDAYS[rule.dayOfWeek]??''}`.trim();
  if(rule.frequency==='MONTHLY')return `${every}月 ${rule.dayOfMonth??1} 号`;
  return `${every}年`;
 }

 function load(){
  try{
   const data=JSON.parse(native.recurringRules());
   if(!data.ok)throw Error(data.error||'周期规则读取失败');
   rules=data.rules||[];
  }catch(error){
   rules=[];
   notify(error.message||'周期规则读取失败');
  }
  return rules;
 }

 function render(){
  load();
  const root=$('recurring-list'),active=rules.filter(rule=>rule.isActive).length;
  $('recurring-entry-state').textContent=rules.length?`${active} 条生效`:'';
  if(!rules.length){
   root.innerHTML='<div class="empty-state">还没有周期记账<br/>房租、订阅、还款可以交给它自动补记</div>';
   return;
  }
  root.innerHTML=rules.map(rule=>`<article class="recurring-card${rule.isActive?'':' recurring-paused'}">
   <div class="recurring-line">
    <b class="recurring-merchant">${escapeText(rule.merchant)}</b>
    <strong class="recurring-amount ${rule.direction==='INCOME'?'positive':''}">${rule.direction==='INCOME'?'+':'−'} ¥ ${money(rule.amountCents)}</strong>
   </div>
   <div class="recurring-meta">
    <span>${escapeText(describe(rule))}</span>
    <span>${rule.nextOn?`下次 ${rule.nextOn}`:'已结束'}</span>
   </div>
   <div class="recurring-meta">
    <span>${escapeText(rule.category)}${rule.accountName?` · ${escapeText(rule.accountName)}`:''}</span>
    <span>${rule.isActive?'':'已暂停'}</span>
   </div>
   <div class="recurring-actions">
    <button type="button" data-recurring-toggle="${rule.id}" aria-pressed="${rule.isActive}">${rule.isActive?'暂停':'启用'}</button>
    <button type="button" data-recurring-edit="${rule.id}">编辑</button>
   </div>
  </article>`).join('');
  root.querySelectorAll('[data-recurring-toggle]').forEach(button=>{
   button.onclick=()=>{
    const rule=rules.find(item=>String(item.id)===button.dataset.recurringToggle);
    if(!rule)return;
    const result=JSON.parse(native.toggleRecurring(rule.id,!rule.isActive));
    if(!result.ok){notify(result.error||'更新失败');return}
    render();
   };
  });
  root.querySelectorAll('[data-recurring-edit]').forEach(button=>{
   button.onclick=()=>open(Number(button.dataset.recurringEdit));
  });
 }

 /** 一级分类可选，二级按「一级/二级」列出，和账单里存的格式一致。 */
 function categoryOptions(direction,selected){
  // categoryTree 的键是小写，规则里的 direction 是大写，这里统一映射。
  const groups=categoryTree[direction==='INCOME'?'income':'expense']||[];
  if(!groups.length)return `<option value="${escapeText(selected||'')}">${escapeText(selected||'未分类')}</option>`;
  return groups.map(group=>`<option value="${escapeText(group.name)}"${group.name===selected?' selected':''}>${escapeText(group.name)}</option>`+
   (group.children||[]).map(child=>{
    // children 可能是字符串，也可能是 {name} 对象，两种都认。
    const name=typeof child==='string'?child:child.name;
    const path=`${group.name}/${name}`;
    return `<option value="${escapeText(path)}"${path===selected?' selected':''}>　${escapeText(name)}</option>`;
   }).join('')).join('');
 }

 function accountOptions(selected){
  if(!accounts.length)return '<option value="">不指定账户</option>';
  return '<option value="">不指定账户</option>'+accounts.map(account=>
   `<option value="${escapeText(account.uid)}"${account.uid===selected?' selected':''}>${escapeText(account.name)}</option>`).join('');
 }

 function open(id){
  const rule=id?rules.find(item=>item.id===id):null;
  const today=localTime(Date.now()).slice(0,10);
  const type=rule?rule.direction:'EXPENSE';
  showSheet(rule?'编辑周期记账':'新建周期记账',`<form id="recurring-form">
   <div class="segmented" id="recurring-direction" role="group" aria-label="收支类型">
    <button type="button" data-direction="EXPENSE" class="${type==='EXPENSE'?'active':''}" aria-pressed="${type==='EXPENSE'}">支出</button>
    <button type="button" data-direction="INCOME" class="${type==='INCOME'?'active':''}" aria-pressed="${type==='INCOME'}">收入</button>
   </div>
   <label class="recurring-field">金额（元）<input id="recurring-amount" type="text" inputmode="decimal" autocomplete="off" placeholder="0.00" value="${rule?String(rule.amountCents/100):''}" required/></label>
   <label class="recurring-field">商户<input id="recurring-merchant" type="text" maxlength="40" autocomplete="off" placeholder="例如：房租" value="${rule?escapeText(rule.merchant):''}" required/></label>
   <label class="recurring-field">分类<select id="recurring-category">${categoryOptions(type,rule?rule.category:'')}</select></label>
   <label class="recurring-field">账户<select id="recurring-account">${accountOptions(rule?rule.accountUid:'')}</select></label>
   <div class="recurring-row">
    <label class="recurring-field">频率<select id="recurring-frequency">
     ${['DAILY','WEEKLY','MONTHLY','YEARLY'].map(value=>`<option value="${value}"${(rule?rule.frequency:'MONTHLY')===value?' selected':''}>${({DAILY:'每天',WEEKLY:'每周',MONTHLY:'每月',YEARLY:'每年'})[value]}</option>`).join('')}
    </select></label>
    <label class="recurring-field">间隔<input id="recurring-interval" type="number" min="1" max="99" value="${rule?rule.intervalCount:1}" required/></label>
   </div>
   <div class="recurring-row">
    <label class="recurring-field" id="recurring-day-of-month-field">每月几号<input id="recurring-day-of-month" type="number" min="1" max="31" value="${rule&&rule.dayOfMonth?rule.dayOfMonth:1}"/></label>
    <label class="recurring-field" id="recurring-day-of-week-field">每周哪天<select id="recurring-day-of-week">
     ${WEEKDAYS.map((name,index)=>`<option value="${index}"${rule&&rule.dayOfWeek===index?' selected':''}>${name}</option>`).join('')}
    </select></label>
   </div>
   <div class="recurring-row">
    <label class="recurring-field">开始日期<input id="recurring-starts-on" type="date" value="${rule?rule.startsOn:today}" required/></label>
    <label class="recurring-field">结束日期<input id="recurring-ends-on" type="date" value="${rule&&rule.endsOn?rule.endsOn:''}"/></label>
   </div>
   <label class="recurring-field">备注<input id="recurring-note" type="text" maxlength="500" autocomplete="off" value="${rule?escapeText(rule.note):''}"/></label>
   <p class="recurring-hint">开始日期之后的日期都会补记；结束日期留空表示一直生效。</p>
   <p id="recurring-error" role="alert" hidden></p>
   <div class="sheet-actions">
    ${rule?'<button type="button" id="recurring-delete">删除</button>':''}
    <button type="submit" class="primary">保存</button>
   </div>
  </form>`);

  let direction=type;
  const syncFields=()=>{
   const frequency=$('recurring-frequency').value;
   $('recurring-day-of-month-field').hidden=frequency!=='MONTHLY';
   $('recurring-day-of-week-field').hidden=frequency!=='WEEKLY';
  };
  $('recurring-frequency').onchange=syncFields;
  syncFields();
  $('recurring-direction').querySelectorAll('[data-direction]').forEach(button=>{
   button.onclick=()=>{
    direction=button.dataset.direction;
    $('recurring-direction').querySelectorAll('[data-direction]').forEach(item=>{
     const active=item.dataset.direction===direction;
     item.classList.toggle('active',active);
     item.setAttribute('aria-pressed',String(active));
    });
    // 收支切换后分类表不同，重建选项并尽量保留同名分类。
    const current=$('recurring-category').value;
    $('recurring-category').innerHTML=categoryOptions(direction,current);
   };
  });

  if(rule)$('recurring-delete').onclick=()=>{
   if(!confirm('删除后不再自动补记，已经记下的账单会保留。'))return;
   const result=JSON.parse(native.deleteRecurring(rule.id));
   if(!result.ok){notify(result.error||'删除失败');return}
   closeSheet();render();notify('周期记账已删除');
  };

  $('recurring-form').onsubmit=event=>{
   event.preventDefault();
   const error=$('recurring-error');
   error.hidden=true;
   const frequency=$('recurring-frequency').value;
   const body={
    id:rule?rule.id:0,
    merchant:$('recurring-merchant').value.trim(),
    category:$('recurring-category').value,
    direction,
    amount:$('recurring-amount').value.trim(),
    note:$('recurring-note').value.trim(),
    accountUid:$('recurring-account').value,
    frequency,
    intervalCount:Number($('recurring-interval').value)||1,
    dayOfMonth:frequency==='MONTHLY'?(Number($('recurring-day-of-month').value)||1):null,
    dayOfWeek:frequency==='WEEKLY'?Number($('recurring-day-of-week').value):null,
    startsOn:$('recurring-starts-on').value,
    endsOn:$('recurring-ends-on').value,
   };
   const result=JSON.parse(native.saveRecurring(JSON.stringify(body)));
   if(!result.ok){
    error.textContent=result.error||'保存失败，请重试';
    error.hidden=false;
    return;
   }
   closeSheet();
   render();
   // 补记在保存时已经发生，告诉用户这次实际写了几笔。
   notify(result.written>0?`已保存，补记 ${result.written} 笔`:'已保存');
   if(typeof refresh==='function')refresh();
  };
 }

 return {render,open};
})();
