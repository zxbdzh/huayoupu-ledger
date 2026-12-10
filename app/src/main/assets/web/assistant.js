/* 账本助手页面：结果卡与逐笔明细只在本地渲染，原生层只把受控状态发给模型。 */
const AssistantScreen = (() => {
  const bridge = window.LedgerNative;
  const assistantIdentity = '<span class="asst-identity"><img src="xiaopu-avatar.png" width="28" height="28" alt=""/><span>小谱</span></span>';
  let snapshot = null;
  let session = null;
  let currentId = null;
  let poller = null;
  let pollDeadline = 0;
  let busy = false;
  // 已渲染过的轮数：轮询会重建整段 HTML，只有新增的轮次才播入场动画，避免反复闪烁。
  let renderedTurns = 0;
  // 统计卡默认收起，用户点「查看统计」才展开；轮询重建 HTML 后按这个集合恢复。
  const expandedStats = new Set();
  // 用户在本机选中的卡行：只描述下一条问句要接着问谁，问句发出后即失效。
  let pendingPick = null;
  // 按次证据只服务下一问，发出、切换会话或新建后立即失效。
  let pendingEvidence = null;

  const el = (id) => document.getElementById(id);
  const money = (cents) => {
    const value = Number(cents || 0);
    const sign = value < 0 ? '−' : '';
    const abs = Math.abs(value);
    return `${sign}¥${Math.floor(abs / 100).toLocaleString()}.${String(abs % 100).padStart(2, '0')}`;
  };
  const day = (ms) => localTime(ms).slice(0, 10);
  /** 对比卡三列很窄，日期省掉年份只保留月-日。 */
  const shortDay = (value) => String(value || '').slice(5) || String(value || '');

  /* ---------- 数据 ---------- */

  function readSnapshot() {
    snapshot = JSON.parse(bridge.assistantSnapshot());
    return snapshot;
  }
  function readSession(id) {
    bridge.assistantShowSession(id);
    const raw = JSON.parse(bridge.assistantSession(id));
    return raw && raw.ok !== false ? raw : null;
  }

  function ensureSession() {
    const list = snapshot?.sessions || [];
    if (currentId && list.some((item) => item.id === currentId)) return currentId;
    currentId = list[0]?.id || null;
    if (!currentId) {
      const created = JSON.parse(bridge.assistantNew());
      currentId = created.ok ? created.session.id : null;
      // 新建后重读列表，否则首次进入会显示「还没有对话」。
      if (currentId) readSnapshot();
    }
    return currentId;
  }

  /* ---------- 渲染 ---------- */

  function open() {
    readSnapshot();
    ensureSession();
    pendingPick = null; pendingEvidence = null;
    session = currentId ? readSession(currentId) : null;
    draw();
    // 内容高度在首帧后才稳定，补一次滚动，确保打开就停在最新一轮。
    scrollBottom();
    requestAnimationFrame(scrollBottom);
    setTimeout(scrollBottom, 120);
    startPolling();
  }

  function close() {
    stopPolling();
    pendingPick = null; pendingEvidence = null;
    // 普通浏览器也会经过关闭回调；有原生桥时仍需清除临时商户授权。
    bridge?.assistantShowSession?.('');
  }

  function startPolling() {
    stopPolling();
    // 运行中加密到 300ms 才能看到逐字出现；空闲时回落，减少无谓读取。
    const tick = () => {
      if (typeof page !== 'undefined' && page !== 'assistant') {
        stopPolling();
        return;
      }
      const before = busy;
      readSnapshot();
      const running = !!snapshot.runningSession;
      busy = running;
      if (running || before) {
        session = currentId ? readSession(currentId) : null;
        drawList();
        drawLog();
        drawComposer();
        // 新内容到达时跟到底部，不打断用户上翻查看历史的手势。
        if (running || before) scrollBottom();
      }
      if (!running && Date.now() > pollDeadline) {
        poller = null;
        return;
      }
      poller = setTimeout(tick, running ? 300 : 900);
    };
    poller = setTimeout(tick, 200);
  }

  function stopPolling() {
    if (poller) clearTimeout(poller);
    poller = null;
  }

  function draw() {
    if (!snapshot) return;
    drawTitle();
    drawList();
    drawLog();
    drawComposer();
    drawSetup();
  }

  /** 顶部显示当前会话标题，切换会话时能一眼确认自己在哪一条。 */
  function drawTitle() {
    const heading = el('asst-title');
    if (!heading) return;
    const current = (snapshot.sessions || []).find((item) => item.id === currentId);
    // 标题来自用户问句或手动改名，只当纯文本写入。
    heading.textContent = (current && current.title) || '账本助手';
  }

  /** 会话按最后活动时间分组，和列表本身的时间倒序一致。 */
  function groupLabel(ms) {
    const now = new Date();
    const start = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
    const dayMs = 86400000;
    if (ms >= start) return '今天';
    if (ms >= start - dayMs) return '昨天';
    if (ms >= start - 7 * dayMs) return '近 7 天';
    if (ms >= start - 30 * dayMs) return '近 30 天';
    return '更早';
  }

  function drawList() {
    const box = el('asst-sessions');
    if (!box) return;
    const items = snapshot.sessions || [];
    // 按组插入小标题，同一组只出现一次。
    let lastGroup = '';
    box.innerHTML = items.length === 0
      ? '<p class="muted small">还没有对话</p>'
      : items.map((item) => {
        const group = groupLabel(item.updatedAt || 0);
        const head = group === lastGroup ? '' : `<p class="asst-group">${group}</p>`;
        lastGroup = group;
        return `${head}
        <button type="button" class="asst-session${item.id === currentId ? ' active' : ''}" data-id="${item.id}">
          <span class="asst-session-title">${escapeHtml(item.title || '新对话')}</span>
          ${item.running ? '<span class="asst-badge">进行中</span>' : ''}
          <span class="asst-session-time">${day(item.updatedAt)}</span>
        </button>`;
      }).join('');
    box.querySelectorAll('.asst-session').forEach((button) => {
      button.onclick = () => {
        currentId = button.dataset.id;
        renderedTurns = 0;
        // 选中的卡行属于原会话，切换后不能继续指向它。
        pendingPick = null; pendingEvidence = null;
        session = readSession(currentId);
        drawList();
        drawLog();
        drawComposer();
        closeHistory();
      };
    });
  }

  function drawLog() {
    const box = el('asst-log');
    if (!box) return;
    const turns = session?.turns || [];
    if (turns.length === 0) {
      renderedTurns = 0;
      const name = snapshot?.memory?.active ? snapshot.memory.name : '';
      const starters = [
        ['fa-chart-simple', '上周哪类花得最多？'],
        ['fa-calendar-days', '这个月比上个月多花了吗？'],
        ['fa-wallet', '这个月的预算还剩多少？'],
      ];
      if (snapshot?.memory?.active && snapshot.memory.merchants.length) starters[2] = ['fa-book-open', '你记住了哪些商户？'];
      box.innerHTML = `<div class="asst-empty">
        ${assistantIdentity}
        <p>${name ? `${escapeHtml(name)}，` : ''}想从哪笔开销聊起？</p>
        <div class="asst-starters">${starters.map(([icon, q]) => `<button type="button" data-q="${q}"><i aria-hidden="true" class="fa-solid ${icon}"></i><span>${q}</span><i aria-hidden="true" class="fa-solid fa-chevron-right"></i></button>`).join('')}</div>
      </div>`;
      // 首页例句不是用户手输原文，发送时按生成问句标记来源。
      box.querySelectorAll('[data-q]').forEach((b) => (b.onclick = () => send(b.dataset.q, true)));
      return;
    }
    box.innerHTML = turns.map((turn, i) => renderTurn(turn, i >= renderedTurns, `${session.id}:${i}`, turns[i - 1])).join('');
    renderedTurns = turns.length;
    box.querySelectorAll('[data-detail]').forEach((button) => {
      button.onclick = () => openDetail(JSON.parse(button.dataset.detail));
    });
    box.querySelectorAll('[data-stats]').forEach((button) => {
      const key = button.dataset.stats;
      const body = button.nextElementSibling;
      // 统计卡是可选内容：默认只显示入口，由用户决定要不要展开。
      const apply = (open) => {
        body.hidden = !open;
        button.setAttribute('aria-expanded', String(open));
        button.textContent = open ? '收起详情' : (button.dataset.label || '查看依据');
      };
      apply(expandedStats.has(key));
      button.onclick = () => {
        const next = !expandedStats.has(key);
        if (next) expandedStats.add(key); else expandedStats.delete(key);
        apply(next);
      };
    });
    // 澄清候选：点选后按原问句重跑，候选由本地提交，模型不参与选择。
    box.querySelectorAll('[data-choice-value]').forEach((button) => {
      button.onclick = () => choose(button.dataset.choiceField, button.dataset.choiceValue, Number(button.dataset.choiceTurn));
    });
    box.querySelectorAll('[data-report-records]').forEach((button) => {
      button.onclick = () => {
        const { detail, category, count, amount, title: evidenceTitle } = JSON.parse(button.dataset.reportRecords);
        const direction = detail.direction;
        const title = evidenceTitle || (category == null ? '本期相关账单' : `${categoryLabel(category || '其他', direction)}账单`);
        showStatisticsDetails(title, detail, direction, category, count, amount,
          (beforeAt, beforeId) => bridge.assistantReportRecords(JSON.stringify(detail), category != null, category ?? '', beforeAt, beforeId));
      };
    });
    // 旧卡片保留原来的账单跳转，报告使用上方的精确筛选。
    box.querySelectorAll('[data-jump-month]').forEach((node) => {
      node.onclick = () => openLedgerFiltered({
        month: node.dataset.jumpMonth,
        query: node.dataset.jumpQuery || '',
        direction: node.dataset.jumpDirection || '',
      });
    });
    // 建议追问与首页例句都是渲染出来的问句：发送时按生成问句标记来源，不能冒充本轮手输。
    box.querySelectorAll('[data-q]').forEach((button) => {
      button.onclick = () => send(button.dataset.q, true);
    });
    // 卡行「问」按钮：只把选中的对象交给本机，下一句仍由用户自己发。
    box.querySelectorAll('[data-pick-turn]').forEach((button) => {
      button.onclick = (event) => {
        event.stopPropagation();
        pick(Number(button.dataset.pickTurn), Number(button.dataset.pickCard), Number(button.dataset.pickRow));
      };
    });
    // 按次证据：先选哪一笔，再勾要发送的字段。
    box.querySelectorAll('[data-evidence-turn]').forEach((button) => {
      button.onclick = (event) => {
        event.stopPropagation();
        openEvidence(Number(button.dataset.evidenceTurn), Number(button.dataset.evidenceCard));
      };
    });
    // 明细卡的行可回到原账单；本机核对仍存在才打开，避免按旧行号指到别的记录。
    box.querySelectorAll('[data-open-turn]').forEach((button) => {
      button.onclick = (event) => {
        event.stopPropagation();
        openRow(Number(button.dataset.openTurn), Number(button.dataset.openCard), Number(button.dataset.openRow), button.getBoundingClientRect());
      };
    });
    // 失败轮的重试沿用上一问原文，但它不是这一轮用户手输，同样按生成问句发送。
    box.querySelectorAll('[data-retry-turn]').forEach((button) => {
      button.onclick = () => retry(Number(button.dataset.retryTurn));
    });
    markPick();
  }

  /** 聊天布局下滚动容器是日志区，进入时定位到最新一轮。 */
  function scrollBottom() {
    const log = el('asst-log');
    if (log) log.scrollTop = log.scrollHeight;
  }

  // 工具名与状态只用于本机展示；参数和结果内容不会出现在这里。
  const TOOL_LABELS = {ledger_summary:'汇总', ledger_breakdown:'排行', ledger_compare:'对比',
    ledger_trend:'逐月', ledger_list:'明细', ledger_budget:'预算'};
  const TOOL_STATUS = {ok:'完成', no_match:'无匹配', invalid_filter:'条件无效',
    unsupported:'不支持', needs_clarification:'待确认', unavailable:'不可用'};
  function renderTrace(tools) {
    if (!Array.isArray(tools) || !tools.length) return '';
    const total = tools.reduce((sum, tool) => sum + (Number(tool.ms) || 0), 0);
    const rows = tools.map((tool) => {
      const name = TOOL_LABELS[tool.name] || tool.name || '查询';
      const status = TOOL_STATUS[tool.status] || tool.status || '';
      const ms = Number(tool.ms) || 0;
      const label = ms >= 1000 ? `${(ms / 1000).toFixed(1)}s` : `${ms}ms`;
      return `<li><span class="asst-trace-name">${escapeHtml(name)}</span>` +
        `<span class="asst-trace-status is-${escapeHtml(tool.status || '')}">${escapeHtml(status)}</span>` +
        `<time>${label}</time></li>`;
    }).join('');
    const totalLabel = total >= 1000 ? `${(total / 1000).toFixed(1)} 秒` : `${total} 毫秒`;
    return `<details class="asst-trace"><summary>查询过程</summary><ul>${rows}</ul><small>共 ${tools.length} 次调用 · ${totalLabel}</small></details>`;
  }

  /** 澄清候选通常是字符串；reference 这类带本机对象的候选允许给出显示名和提交值。 */
  function choiceText(candidate) {
    return typeof candidate === 'string' ? candidate
      : String(candidate?.label || candidate?.name || candidate?.value || '');
  }
  function choiceValue(candidate) {
    return typeof candidate === 'string' ? candidate
      : String(candidate?.value || candidate?.label || candidate?.name || '');
  }

  function renderTurn(turn, isNew, key, previous) {
    const state = turn.state || 'completed';
    const status = turn.status || '';
    const cards = turn.cards || [];
    // 行选择交给原生层时使用原始 turn.cards 下标；按类型过滤后不能重新编号。
    const indexed = cards.map((card, index) => ({ card, index }));
    const reports = indexed.filter((item) => item.card.kind === 'report').map((item) => item.card);
    // 新的明细回答以可见账单行为正文依据；旧快照的长说明和折叠入口照常可读。
    const isInline = ({ card }) => card.kind === 'list' && card.presentation === 'inlineRecords' && card.rows?.length;
    const records = indexed.filter(isInline);
    const stats = indexed.filter((item) => item.card.kind !== 'report' && !isInline(item));
    const evidenceLabel = stats.length === 1 ? ({summary:'看收支明细', breakdown:'看完整排行', trend:'看分期走势', list:'看账单明细', compare:'看对比详情'}[stats[0].card.kind] || '查看依据') : '查看查询依据';
    // 名签与聊天已有的时间分组一致；缺时间的旧会话也要能认出第一位发言者。
    const startsGroup = !previous || (turn.createdAt && (!previous.createdAt ||
      day(turn.createdAt) !== day(previous.createdAt) || turn.createdAt - previous.createdAt >= 5 * 60 * 1000));
    const showTime = turn.createdAt && startsGroup;
    // 每条说明带错误标记，失败文案单独着色，其余保持中性灰。
    const notes = [];
    // 已有流式文本时不再显示「正在查询」；卡片先到时换成整理说明的提示。
    if (state === 'running' && !turn.explanation) {
      notes.push({ text: cards.length ? '查到了，正在整理…' : '正在回应…' });
    }
    else if (state === 'interrupted') notes.push({ text: '已停止查询' });
    else if (state === 'failed') notes.push({ text: turn.error || '这次没查成，可以重试', error: true });
    // 已经有具体答复时，别在它前面重复显示一条通用状态。
    else if (status && status !== 'ok' && !turn.explanation) notes.push({ text: statusText(status) });
    // 澄清卡：候选来自本地查询，用户点一下就把选择带回原问句。
    const choice = turn.choice;
    const actionable = !busy && state === 'completed' && session?.turns?.at(-1) === turn;
    // 失败轮可以原地重试；旧问句按生成问句重发，不算这一轮的手输原文。
    const retryable = !busy && state === 'failed' && session?.turns?.at(-1) === turn;
    const turnIndex = Number(key.slice(key.lastIndexOf(':') + 1));
    const choicePrompt = choice?.field === 'advice' ? '想听听怎么调整开销吗？'
      : choice?.field === 'habit' ? `最近有几天在「${choice.merchant}」消费。要记住这个商户吗？`
      : choice?.field === 'reason' ? '想按完整期间核对，先选一段来比：'
      : choice?.field === 'reference' ? '你想接着问哪一项？' : '';
    const choices = choice && Array.isArray(choice.candidates) && choice.candidates.length
      ? `${choicePrompt ? `<p class="asst-note">${escapeHtml(choicePrompt)}</p>` : ''}<div class="asst-choices">${choice.candidates.map((candidate) =>
          `<button type="button" class="asst-choice" style="min-height:48px" ${actionable ? '' : 'disabled'} data-choice-field="${escapeHtml(choice.field)}" data-choice-turn="${turnIndex}" data-choice-value="${escapeHtml(choiceValue(candidate))}">${escapeHtml(choiceText(candidate))}</button>`).join('')}</div>`
      : '';
    const followUps = !choice && session?.turns?.at(-1) === turn ? followUpsFor(turn) : [];
    return `<div class="asst-turn${isNew ? ' is-new' : ''}">
      ${showTime ? `<time class="asst-time" datetime="${new Date(turn.createdAt).toISOString()}">${formatTime(turn.createdAt)}</time>` : ''}
      <div class="asst-question">${escapeHtml(turn.question || '')}</div>
      <div class="asst-answer">
        ${startsGroup ? assistantIdentity : ''}
        ${notes.map((note) => `<p class="asst-note${note.error ? ' is-error' : ''}">${escapeHtml(note.text)}</p>`).join('')}
        ${turn.explanation ? `<div class="asst-note asst-md${state === 'running' ? ' is-streaming' : ''}">${renderMarkdown(turn.explanation)}</div>` : ''}
        ${state === 'failed' && turn.errorDetail ? `<p class="asst-diag">诊断码：${escapeHtml(turn.errorDetail)}</p>` : ''}
        ${records.map(({card, index}) => renderRecordList(card, turnIndex, index)).join('')}
        ${retryable ? `<div class="asst-choices"><button type="button" class="asst-choice" style="min-height:48px" data-retry-turn="${turnIndex}">再试一次</button></div>` : ''}
        ${choices}
        ${reports.map(renderReport).join('')}
        ${stats.length ? `<div class="asst-stats">
          <button type="button" class="asst-stats-toggle" data-stats="${escapeHtml(key)}" data-label="${evidenceLabel}" aria-expanded="false">${evidenceLabel}</button>
          <div class="asst-stats-body" hidden>${stats.map((item) => renderCard(item.card, turnIndex, item.index)).join('')}</div>
        </div>` : ''}
        ${renderTrace(turn.tools)}
        ${followUps.length ? `<div class="asst-follow" role="group" aria-label="继续问">${followUps.map(([label, q]) =>
          `<button type="button" data-q="${escapeHtml(q)}" aria-label="${escapeHtml(q)}">${escapeHtml(label)}</button>`).join('')}</div>` : ''}
      </div>
    </div>`;
  }

  /**
   * 把卡片实际查询范围说成口语，追问才能沿用眼前这段日期。
   * 卡片没有日期时返回空串，问句退化成不带范围的通用说法，不能硬写「这个月」。
   */
  function scopeLabel(card) {
    const from = String(card?.from || '').slice(0, 10);
    const through = String(card?.through || '').slice(0, 10);
    const shape = /^(\d{4})-(\d{2})-(\d{2})$/;
    const start = shape.exec(from);
    const end = shape.exec(through);
    if (!start || !end) return '';
    const [startYear, startMonth, startDay] = start.slice(1).map(Number);
    const [endYear, endMonth, endDay] = end.slice(1).map(Number);
    const now = new Date();
    const pad = (value) => String(value).padStart(2, '0');
    const thisMonth = `${now.getFullYear()}-${pad(now.getMonth() + 1)}`;
    const previous = new Date(now.getFullYear(), now.getMonth() - 1, 1);
    const lastMonth = `${previous.getFullYear()}-${pad(previous.getMonth() + 1)}`;
    const monthEnd = (year, month) => `${year}-${pad(month)}-${pad(new Date(year, month, 0).getDate())}`;
    const month = from.slice(0, 7);
    if (startYear === endYear && startMonth === endMonth) {
      // 月初到今天，或完整自然月，口语就是「这个月 / 上个月」。
      if (startDay === 1 && month === thisMonth && endDay === now.getDate()) return '这个月';
      if (startDay === 1 && through === monthEnd(startYear, startMonth)) {
        return month === lastMonth ? '上个月' : `${startYear}年${startMonth}月`;
      }
      return `${startYear}年${startMonth}月${startDay}日到${endDay}日`;
    }
    const endYearLabel = startYear === endYear ? '' : `${endYear}年`;
    return `${startYear}年${startMonth}月${startDay}日到${endYearLabel}${endMonth}月${endDay}日`;
  }

  /** 两个可点的追问，只用卡里已查到的范围和对象，不额外请模型生成。 */
  function followUpsFor(turn) {
    if (turn.state !== 'completed' || (turn.status && turn.status !== 'ok')) return [];
    const card = (turn.cards || [])[0];
    if (!card) return [];
    const word = card.direction === 'INCOME' || turn.carry?.direction === 'income' ? '收入' : '支出';
    const scope = scopeLabel(card);
    const ranking = ['按分类看看', `${scope}${word}按分类排行`];
    const topTwo = ['看最大的两笔', `${scope}金额最大的两笔${word}是哪两笔？`];
    let options;
    if (card.kind === 'breakdown' && card.rows?.length) {
      const group = card.groupBy === 'merchant' ? '那家店' : '那一类';
      options = [['看看最多的两笔', `${group}最大的两笔呢？`], ranking];
      if (card.groupBy === 'category') options[1] = ['按商户看看', `${scope}${word}按商户排行`];
    } else if (card.kind === 'list' && card.presentation === 'inlineRecords' && card.rows?.length) {
      const period = scope === '上个月' ? '这个月' : '上个月';
      options = [['看看第一笔', '看看第一笔。'], [`换成${period}`, `换成${period}。`]];
    } else if (card.kind === 'summary') {
      options = [ranking, topTwo];
    } else if (card.kind === 'compare' || card.kind === 'report') {
      // 差额卡先回答「多花在哪」，比再排一次序更贴近刚才的发现。
      const more = Number(card.delta) > 0;
      options = [[`${more ? '多' : '少'}花在哪几类`, `${scope}${word}按分类排行`], ['看主要商户', `${scope}${word}按商户排行`]];
    } else if (card.kind === 'budget') {
      options = [['哪类花最多', `${scope}${word}按分类排行`], ['这个月收支多少', `${scope}收支多少`]];
    } else {
      options = [ranking, ['看主要商户', `${scope}${word}按商户排行`]];
    }
    return options.filter(([, question]) => question !== turn.question);
  }

  function renderReport(card) {
    const income = card.direction === 'INCOME';
    const name = income ? '收入' : '支出';
    const rows = card.rows || [];
    // 后端按未取整的比例给出趋势；差额不足一分时仍显示涨跌，而不是误报持平。
    const trend = card.trend || (card.delta > 0 ? 'higher' : card.delta < 0 ? 'lower' : 'flat');
    const headline = card.base == null ? '历史记录不足，暂无法比较同期变化'
      : trend === 'flat' ? '较前三个月同期月均持平'
      : `较前三个月同期月均${trend === 'higher' ? '增加' : '减少'}`;
    const basePeriods = (card.basePeriods || []).map((period) => `${period.from} 至 ${period.through}`).join('、');
    const signed = (value) => `${value > 0 ? '+' : ''}${money(value)}`;
    const tone = trend === 'higher' ? (income ? 'is-good' : 'is-bad')
      : trend === 'lower' ? (income ? 'is-bad' : 'is-good') : '';
    const jump = (category, count, amount) => escapeHtml(JSON.stringify({ detail: card.detail, category, count, amount }));
    const label = (category) => categoryLabel(category || '其他', card.direction);
    const peak = Number(rows[0]?.delta) || 1;
    const extraFilters = (card.filters || []).filter((filter) => !['日期', '方向'].includes(filter.label));
    // 横条只表示增加额，金额标签给出精确数值，点整行核对本期账单。
    return `<section class="asst-card asst-report" aria-label="本期${name}报告">
      <div class="asst-report-total"><span>本期${name}</span><strong>${money(card.current)}</strong></div>
      <div class="asst-report-meta">${escapeHtml(card.from)} 至 ${escapeHtml(card.through)} · ${Number(card.count)} 笔</div>
      <div class="asst-report-compare"><span>${headline}</span>${card.base == null || trend === 'flat' ? '' :
        `<strong class="${tone}">${card.delta === 0 ? '' : signed(card.delta)}${card.ratio == null ? '' : `（${(Math.abs(card.ratio) * 100).toFixed(1)}%）`}</strong>`}</div>
      ${card.base == null ? '' : `<div class="asst-report-meta">同期月均 ${money(card.base)} · 较上月同期 ${signed(card.previousDelta)}</div>`}
      ${basePeriods ? `<div class="asst-report-meta">比较日期：${escapeHtml(basePeriods)}</div>` : ''}
      ${extraFilters.length ? `<div class="asst-report-meta">${escapeHtml(extraFilters.map((item) => `${item.label}：${item.value}`).join(' · '))}</div>` : ''}
      ${rows.length ? `<div class="asst-report-groups ${income ? 'is-income' : ''}">
        <h3>${name}增加最多的分类</h3>
        ${rows.map((row) => `<button type="button" class="asst-report-row" data-report-records="${jump(row.name, row.count, row.amount)}">
          <span>${escapeHtml(label(row.name))}</span><strong>${signed(row.delta)}</strong>
          <span class="asst-trend-bar" aria-hidden="true"><i style="width:${Math.round(Number(row.delta) / peak * 100)}%"></i></span>
        </button>`).join('')}
      </div>` : ''}
      <button type="button" class="asst-report-open" data-report-records="${jump(null, card.count, card.current)}">查看全部相关账单 <span aria-hidden="true">›</span></button>
      ${(card.basePeriods || []).filter((period) => period.detail).map((period) => `<button type="button" class="asst-report-open" data-report-records="${escapeHtml(JSON.stringify({ detail: period.detail, category: null, count: period.count, amount: period.amount, title: `${period.from} 至 ${period.through} 对比依据` }))}">核对 ${escapeHtml(period.from.slice(0, 7))} 同期账单 <span aria-hidden="true">›</span></button>`).join('')}
    </section>`;
  }

  /** 行内「问」按钮：只把这一行交给本机，下一句问句仍由用户发起。 */
  function pickButton(turn, card, row, name, label = '问') {
    return `<button type="button" class="asst-row-pick" data-pick-turn="${turn}" data-pick-card="${card}" data-pick-row="${row}" data-idle-label="${label}" aria-pressed="false" aria-label="选中 ${escapeHtml(name)} 继续问">${label}</button>`;
  }

  /** 明细卡里的条目和范围来自本机快照。按原行号继续追问或核对原账单。 */
  function renderRecordList(card, turn, index) {
    const shortDate = (iso) => {
      const parts = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(iso || ''));
      return parts ? `${Number(parts[2])}月${Number(parts[3])}日` : '';
    };
    const filters = (card.filters || []).filter(f => f.label !== '日期' && f.label !== '方向').map(f => f.value).filter(Boolean);
    const sameYear = card.from?.slice(0, 4) === card.through?.slice(0, 4);
    const range = card.from === card.through && shortDate(card.from) ? `${card.from.slice(0, 4)}年${shortDate(card.from)}`
      : sameYear && shortDate(card.from) && shortDate(card.through) ? `${card.from.slice(0, 4)}年${shortDate(card.from)} – ${shortDate(card.through)}` : scopeLabel(card);
    const rows = card.rows.map((row, i) => {
      const merchant = row.merchant || '未填写商户';
      const date = row.occurredAt > 0 ? shortDate(day(row.occurredAt)) : '';
      const meta = [date, filters.includes(row.category) ? '' : row.category, row.state === 'REVIEW' ? '待确认' : ''].filter(Boolean).join(' · ');
      const isIncome = row.direction === 'INCOME';
      const knownAmount = typeof row.amount === 'number' && Number.isFinite(row.amount);
      const amount = knownAmount ? `${isIncome && row.amount > 0 ? '+' : ''}${money(row.amount)}` : '金额待核实';
      return `<div class="asst-row asst-record-line">
        <button type="button" class="asst-row-open" data-open-turn="${turn}" data-open-card="${index}" data-open-row="${i}" aria-label="打开${escapeHtml(merchant)}的原账单，${escapeHtml([date, row.category, amount].filter(Boolean).join('，'))}">
          ${categoryBadge(row.category || '其他', row.direction)}
          <span class="asst-record-who"><span class="asst-name">${escapeHtml(merchant)}</span><small>${escapeHtml(meta)}</small></span>
          <strong class="asst-record-amount${isIncome ? ' is-income' : ''}">${escapeHtml(amount)}</strong>
        </button>${pickButton(turn, index, i, merchant, '问这笔')}
      </div>`;
    }).join('');
    const caption = [range, ...filters].filter(Boolean).join(' · ');
    return `<section class="asst-records" aria-label="对应账单"><div class="asst-records-caption">${escapeHtml(caption)}</div>${rows}
      <button type="button" class="asst-detail" data-evidence-turn="${turn}" data-evidence-card="${index}">发一笔给模型解释</button>
    </section>`;
  }

  function renderCard(card, turnIndex, cardIndex) {
    const filters = (card.filters || []).map((f) => `${f.label}：${f.value}`).join(' · ');
    const detail = escapeHtml(JSON.stringify(card.detail || {}));
    const head = `<div class="asst-card-head">${escapeHtml(filters)}</div>`;
    // 跳账单列表只需月份、方向和关键词；完整区间仍在卡片条件里展示。
    const carry = card.detail?.carry || {};
    const month = String(carry.from || card.from || '').slice(0, 7);
    let body = '';
    let hint = '';
    if (card.kind === 'summary') {
      const t = card.totals || {};
      body = `<div class="asst-summary">
        ${stat('收入', money(t.income), `${t.incomeCount} 笔`, { month, direction: 'INCOME' })}
        ${stat('支出', money(t.expense), `${t.expenseCount} 笔`, { month, direction: 'EXPENSE' })}
        ${stat('结余', money(t.balance), '')}
      </div>`;
      hint = '点收入或支出可查看原始账单';
    } else if (card.kind === 'breakdown') {
      const direction = card.direction || carry.direction || '';
      // 分类行用统计页同一套图标，商户分组没有图标时退回首字。
      body = (card.rows || []).map((row, rowIndex) => `<div class="asst-row is-jump"
          data-jump-month="${escapeHtml(month)}" data-jump-query="${escapeHtml(row.name)}"
          data-jump-direction="${escapeHtml(direction)}">
        ${categoryBadge(row.name, card.direction)}
        <span class="asst-name">${escapeHtml(row.name)}</span>
        <span class="asst-amount">${money(row.amount)}</span>
        <span class="asst-count">${row.count} 笔</span>
        ${pickButton(turnIndex, cardIndex, rowIndex, row.name)}
      </div>`).join('');
      hint = '点分类或商户可查看原始账单，点「问」沿这一项继续追问';
    } else if (card.kind === 'compare') {
      const ratio = card.ratio == null ? '' : `${(card.ratio * 100).toFixed(1)}%`;
      const delta = Number(card.delta || 0);
      // 颜色看「对用户是否有利」：支出少花是好事，收入多赚才是好事，不能只看正负。
      const income = card.direction === 'INCOME';
      const tone = delta === 0 ? '' : (income ? delta > 0 : delta < 0) ? ' is-good' : ' is-bad';
      // 趋势折线图标在 12px 下会糊成波浪线，改用实心箭头更清楚。
      const arrow = delta === 0 ? 'fa-minus' : delta > 0 ? 'fa-arrow-up' : 'fa-arrow-down';
      const unit = card.metric === 'count' ? (value) => `${Number(value)} 笔` : money;
      const evidence = (label, detail, count, amount) => `<button type="button" class="asst-detail" style="min-height:48px" data-report-records="${escapeHtml(JSON.stringify({ detail, category: null, count, amount, title: label }))}">${label}</button>`;
      body = `<div class="asst-summary">
        ${stat('本期', unit(card.current), `${shortDay(card.from)} ~ ${shortDay(card.through)}`)}
        ${stat('对比期', unit(card.base), `${shortDay(card.baseFrom)} ~ ${shortDay(card.baseThrough)}`)}
        <div class="asst-stat asst-delta${tone}"><span>差额</span>
          <strong><i class="fa-solid ${arrow}" aria-hidden="true"></i>${unit(Math.abs(delta))}</strong>
          <small>${ratio}</small></div>
      </div>${card.baseDetail ? evidence('查看本期依据', card.detail, card.currentCount, card.metric === 'count' ? undefined : card.current) +
        evidence('查看对比期依据', card.baseDetail, card.baseCount, card.metric === 'count' ? undefined : card.base) : ''}`;
    } else if (card.kind === 'trend') {
      // 不引图表库：用按最大值归一化的浅条表达走势，空桶也保留一行，看出断档。
      const income = card.direction === 'INCOME';
      const series = card.series || [];
      const peak = Math.max(1, ...series.map((row) => Number(income ? row.income : row.expense) || 0));
      body = series.map((row) => {
        const amount = Number(income ? row.income : row.expense) || 0;
        const count = Number(income ? row.incomeCount : row.expenseCount) || 0;
        const values = `<span class="asst-name">${escapeHtml(row.label)}</span>
          <span class="asst-trend-bar" aria-hidden="true"><i style="width:${Math.round(amount / peak * 100)}%"></i></span>
          <span class="asst-amount">${money(amount)}</span>
          <span class="asst-count">${count} 笔</span>`;
        if (!row.detail) return `<div class="asst-row asst-trend">${values}</div>`;
        // 逐月明细沿用原查询筛选，不跳到会忽略分类的通用统计页。
        const title = `${row.label}账单依据`;
        const evidence = escapeHtml(JSON.stringify({ detail: row.detail, category: null, count, amount, title }));
        // 通用证据按钮使用 flex；月份行须保留四列网格，否则金额横条会被挤没。
        return `<button type="button" class="asst-row asst-trend asst-report-open" style="display:grid" aria-label="${escapeHtml(title)}" data-report-records="${evidence}">${values}</button>`;
      }).join('');
      if (series.some((row) => row.detail)) hint = '点月份查看对应账单';
    } else if (card.kind === 'list') {
      // 明细行可继续追问，也可核对原账单；原账单由原生层重新验证这条仍指向同一笔。
      body = (card.rows || []).map((row, rowIndex) => `<div class="asst-row is-list">
        ${categoryBadge(row.category || row.merchant || '其他', row.direction)}
        <span class="asst-name">${escapeHtml(row.merchant || '未填写商户')}
          <span class="asst-sub">${escapeHtml(row.category || '')} · ${day(row.occurredAt)}</span></span>
        <span class="asst-amount">${money(row.amount)}</span>
        <span class="asst-row-actions">
          ${pickButton(turnIndex, cardIndex, rowIndex, row.merchant || '这笔账单')}
          <button type="button" class="asst-row-open" data-open-turn="${turnIndex}" data-open-card="${cardIndex}" data-open-row="${rowIndex}" aria-label="打开 ${escapeHtml(row.merchant || '这笔账单')} 的原账单">账单</button>
        </span>
      </div>`).join('');
      hint = '点「问」沿这一笔继续追问，点「账单」核对原始记录';
    }
    return `<div class="asst-card">${head}${body}
      ${hint ? `<p class="asst-hint">${hint}</p>` : ''}
      ${card.baseDetail ? '' : `<button type="button" class="asst-detail" data-detail="${detail}">在统计中查看明细</button>`}
    </div>`;
  }

  /** 只生成固定的排版标签；先转义全文，模型给的 HTML 和链接均按文本展示。 */
  function renderMarkdown(text) {
    // 同一遍识别行内语法，防止代码里的星号再次被当成强调标记。
    const inline = (line) => line.replace(
      /(`+)(.+?)\1|\*\*(.+?)\*\*|__(.+?)__|~~(.+?)~~|\*([^*]+)\*/g,
      (match, ticks, code, bold, underlineBold, strike, italic) => {
        if (ticks) return `<code>${code}</code>`;
        if (bold || underlineBold) return `<strong>${bold || underlineBold}</strong>`;
        if (strike) return `<del>${strike}</del>`;
        return `<em>${italic}</em>`;
      }
    );
    const lines = escapeHtml(text || '').replace(/\r\n?/g, '\n').split('\n');
    const out = [];
    const paragraph = [];
    const lists = [];
    const closeParagraph = () => {
      if (paragraph.length) out.push(`<p>${paragraph.splice(0).map(inline).join('<br>')}</p>`);
    };
    const closeList = () => out.push(`</li></${lists.pop().tag}>`);
    const closeLists = () => { while (lists.length) closeList(); };
    let fence = null;
    let code = [];
    const closeCode = () => {
      out.push(`<pre><code>${code.join('\n')}</code></pre>`);
      code = [];
      fence = null;
    };
    for (const raw of lines) {
      // 未闭合的代码围栏也即时展示已到达的文本，下一次流式渲染会自然补齐。
      if (fence) {
        const end = raw.match(/^ {0,3}(`{3,}|~{3,})\s*$/);
        if (end && end[1][0] === fence[0] && end[1].length >= fence.length) closeCode();
        else code.push(raw);
        continue;
      }
      const start = raw.match(/^ {0,3}(`{3,}|~{3,})(.*)$/);
      if (start) {
        closeParagraph();
        closeLists();
        fence = start[1];
        continue;
      }
      if (!raw.trim()) {
        closeParagraph();
        // 列表项之间的空行不拆散编号，后续块出现时再关闭列表。
        continue;
      }
      const item = raw.match(/^(\s*)(?:([-+*])|([0-9]{1,9})[.)])\s+(.*)$/);
      if (item) {
        closeParagraph();
        const indent = item[1].replace(/\t/g, '    ').length;
        const tag = item[2] ? 'ul' : 'ol';
        while (lists.length && indent < lists[lists.length - 1].indent) closeList();
        let parent = lists[lists.length - 1];
        if (parent && indent === parent.indent && tag !== parent.tag) {
          closeList();
          parent = lists[lists.length - 1];
        }
        if (!parent || indent > parent.indent) {
          // 起始编号只来自数字匹配，正文始终不进入 HTML 属性。
          const number = tag === 'ol' ? ` start="${Number(item[3])}"` : '';
          out.push(`<${tag}${number}>`);
          lists.push({ tag, indent });
        } else out.push('</li>');
        out.push(`<li>${inline(item[4])}`);
        continue;
      }
      // 缩进续行属于当前列表项，避免模型把一条说明折行后拆成独立段落。
      if (lists.length && raw.match(/^\s*/)[0].length > lists[lists.length - 1].indent) {
        out.push(`<br>${inline(raw.trim())}`);
        continue;
      }
      closeLists();
      const heading = raw.match(/^ {0,3}(#{1,6})\s+(.+?)\s*#*\s*$/);
      if (heading) {
        closeParagraph();
        const level = heading[1].length;
        out.push(`<h${level}>${inline(heading[2])}</h${level}>`);
      } else if (/^ {0,3}(?:-\s*){3,}$|^ {0,3}(?:\*\s*){3,}$|^ {0,3}(?:_\s*){3,}$/.test(raw)) {
        closeParagraph();
        out.push('<hr>');
      } else if (/^ {0,3}&gt;(?:\s|$)/.test(raw)) {
        closeParagraph();
        const quote = inline(raw.replace(/^ {0,3}&gt;\s?/, ''));
        // 连续引用合为一个块，保留各行之间的换行。
        if (out[out.length - 1]?.endsWith('</p></blockquote>')) {
          out[out.length - 1] = out[out.length - 1].replace(/<\/p><\/blockquote>$/, `<br>${quote}</p></blockquote>`);
        } else out.push(`<blockquote><p>${quote}</p></blockquote>`);
      } else {
        paragraph.push(raw.trim());
      }
    }
    if (fence) closeCode();
    closeParagraph();
    closeLists();
    return out.join('');
  }

  function stat(label, value, sub, jump = null) {
    const attrs = jump
      ? ` data-jump-month="${escapeHtml(jump.month || '')}" data-jump-query="${escapeHtml(jump.query || '')}" data-jump-direction="${escapeHtml(jump.direction || '')}"`
      : '';
    return `<div class="asst-stat${jump ? ' is-jump' : ''}"${attrs}><span>${escapeHtml(label)}</span><strong>${value}</strong><small>${escapeHtml(sub || '')}</small></div>`;
  }

  function statusText(status) {
    return {
      running: '正在查询…',
      ok: '已为你查到，结果见下方卡片',
      no_match: '这段时间没有符合条件的账单',
      needs_clarification: '条件有歧义，请补充说明',
      invalid_filter: '条件无效，请调整后再问',
      unsupported: '这个请求超出只读查账范围',
      unavailable: '本地查询暂时不可用',
      failed: '查询失败，可重试',
    }[status] || '';
  }

  let setupRequested = false;

  function drawComposer() {
    const allowed = !!snapshot?.allowed;
    const setupOpen = !allowed || setupRequested;
    const input = el('asst-question');
    const sendButton = el('asst-send');
    const stopButton = el('asst-stop');
    if (!input) return;
    // 查询中仍可输入，至少能发 /停止。
    input.disabled = setupOpen;
    sendButton.hidden = busy;
    stopButton.hidden = !busy;
    sendButton.disabled = setupOpen || busy;
    input.placeholder = !allowed ? '请先确认发送范围'
      : pendingEvidence ? '想就这条账问什么？'
      : pendingPick ? '想接着问什么？' : '想聊哪笔开销？';
    // 展开设置时整页可滚动，避免长地址或说明被裁掉。
    el('assistant').classList.toggle('setup-open', setupOpen);
  }

  function drawSetup(addressChanged = false) {
    const box = el('asst-setup');
    if (!box) return;
    const config = snapshot || {};
    let toggle = el('asst-settings');
    if (!toggle) {
      toggle = document.createElement('button');
      toggle.type = 'button';
      toggle.id = 'asst-settings';
      toggle.innerHTML = '<i aria-hidden="true" class="fa-solid fa-sliders"></i>';
      toggle.setAttribute('aria-label', '助手设置');
      toggle.title = '助手设置';
      toggle.setAttribute('aria-controls', 'asst-setup');
      el('asst-history-open').before(toggle);
      toggle.onclick = () => {
        readSnapshot();
        setupRequested = !setupRequested;
        drawComposer();
        drawSetup();
      };
    }
    toggle.hidden = !config.allowed;
    box.hidden = !!config.allowed && !setupRequested;
    toggle.setAttribute('aria-expanded', String(!box.hidden));
    if (box.hidden) return;

    const baseUrl = config.baseUrl || '';
    box.innerHTML = `
      <div class="asst-setup-heading"><button type="button" id="asst-memory-open">本机偏好</button></div>
      <label class="asst-field"><input type="checkbox" id="asst-enabled" ${config.enabled ? 'checked' : ''}> 开启账本助手</label>
      <p class="muted small asst-address" id="asst-service-address">实际发送地址：<strong>${escapeHtml(baseUrl || '未配置，请先在 AI 设置中填写')}</strong></p>
      <p class="asst-warn" id="asst-disclosure"><strong>会发送</strong>：你主动输入并发送的问题原文（包括你自行输入的名称和金额）、追问所需的脱敏历史线索、查询状态，以及账单统计数字（如金额、笔数）、统计日期、收支方向和匿名分组。<br><strong>账本中不会发送</strong>：商户、分类名、备注、账户、标签、截图和逐笔记录。</p>
      <label class="asst-field"><input type="checkbox" id="asst-consent" ${!addressChanged && config.chatConsent ? 'checked' : ''}> 我同意向此地址发送对话</label>
      <label class="asst-field"><input type="checkbox" id="asst-summary-consent" ${!addressChanged && config.summaryConsent ? 'checked' : ''}> 我同意向此地址发送账单统计摘要</label>
      <label class="asst-field"><input type="checkbox" id="asst-raw-consent" ${!addressChanged && config.rawQuestionConsent ? 'checked' : ''}> 我同意向此地址原样发送我主动输入的问题原文（含自行输入的名称和金额）</label>
      <label class="asst-field">助手文本模型<input id="asst-model" value="${escapeHtml(config.model || '')}" placeholder="例如 gpt-4o-mini"></label>
      <div class="asst-actions">
        <button type="button" id="asst-save">保存</button>
        <button type="button" id="asst-test">测试连接</button>
        <button type="button" id="asst-probe">测试工具能力</button>
        <button type="button" id="asst-open-ai">打开 AI 设置</button>
      </div>
      <p class="muted small" id="asst-test-result" role="status">${escapeHtml(config.testResult || '')}</p>`;
    el('asst-memory-open').onclick = openMemory;
    // 轮询可能更新 snapshot，授权提交仍须使用眼前这份表单显示的地址。
    el('asst-save').onclick = () => saveSetup(baseUrl);
    el('asst-test').onclick = () => test(false);
    el('asst-probe').onclick = () => test(true);
    el('asst-open-ai').onclick = () => { setupRequested = false; go('vision-ai'); };
  }

  function openMemory() {
    const profile = readSnapshot().memory;
    const merchants = profile.merchants || [];
    showSheet('本机偏好', `<div class="asst-memory">
      <label class="asst-memory-switch"><input type="checkbox" id="asst-memory-active" ${profile.active ? 'checked' : ''}> 使用本机偏好</label>
      <label for="asst-memory-name">称呼 <span class="muted">（选填）</span></label>
      <input class="month-input" type="text" id="asst-memory-name" maxlength="24" value="${escapeHtml(profile.name)}">
      <label for="asst-memory-style">查账回答偏好</label>
      <select class="month-input" id="asst-memory-style">
        <option value="">默认</option>
        <option value="brief" ${profile.style === 'brief' ? 'selected' : ''}>简短一点</option>
        <option value="detailed" ${profile.style === 'detailed' ? 'selected' : ''}>多说一点依据</option>
      </select>
      <section aria-label="已记住的商户">
        <h3>已记住的商户</h3>
        ${merchants.length ? `<ul>${merchants.map((name, index) => `<li><span>${escapeHtml(name)}</span>
          <button type="button" data-forget-merchant="${index}" aria-label="移除 ${escapeHtml(name)}">移除</button></li>`).join('')}</ul>` : '<p class="muted">还没有记住的商户</p>'}
      </section>
      <p class="muted asst-memory-note">称呼和商户名只存这台设备。发送查账统计以生成回答时，会一并发送所选的回答风格。</p>
      <p id="asst-memory-status" role="status" hidden></p>
      <div class="sheet-actions"><button type="button" class="primary" id="asst-memory-save">保存偏好</button></div>
    </div>`);
    const showError = (message) => {
      const status = el('asst-memory-status');
      status.textContent = message;
      status.hidden = false;
    };
    el('asst-memory-save').onclick = () => {
      const result = JSON.parse(bridge.assistantSaveMemory(JSON.stringify({
        active: el('asst-memory-active').checked,
        name: el('asst-memory-name').value,
        style: el('asst-memory-style').value,
      })));
      if (!result.ok) return showError(result.error);
      closeSheet();
      readSnapshot();
      session = currentId ? readSession(currentId) : null;
      drawLog();
      notify('已保存本机偏好');
    };
    el('sheet').querySelectorAll('[data-forget-merchant]').forEach((button) => {
      button.onclick = () => {
        const result = JSON.parse(bridge.assistantForgetMerchant(merchants[Number(button.dataset.forgetMerchant)]));
        if (!result.ok) return showError(result.error);
        const entry = button.closest('li');
        const list = entry.parentElement;
        entry.remove();
        if (!list.children.length) {
          const empty = document.createElement('p');
          empty.className = 'muted';
          empty.textContent = '还没有记住的商户';
          list.replaceWith(empty);
        }
        notify('已移除商户');
      };
    });
  }

  /* ---------- 交互 ---------- */

  function saveSetup(baseUrl) {
    const model = el('asst-model').value.trim();
    const result = JSON.parse(bridge.saveAssistant(JSON.stringify({
      enabled: el('asst-enabled').checked,
      chatConsent: el('asst-consent').checked,
      summaryConsent: el('asst-summary-consent').checked,
      rawQuestionConsent: el('asst-raw-consent').checked,
      model,
      baseUrl,
    })));
    if (result.ok === false) {
      if (result.addressChanged) {
        readSnapshot();
        setupRequested = true;
        drawComposer();
        drawSetup(true);
        el('asst-model').value = model;
      }
      el('asst-test-result').textContent = result.error || '保存失败';
      return;
    }
    setupRequested = false;
    readSnapshot();
    draw();
  }

  function test(withTools) {
    el('asst-test-result').textContent = '测试中…';
    bridge.testAssistant(withTools);
    setTimeout(() => {
      readSnapshot();
      if (el('asst-test-result')) el('asst-test-result').textContent = snapshot?.testResult || '测试中…';
    }, 1200);
    setTimeout(() => {
      readSnapshot();
      if (el('asst-test-result')) el('asst-test-result').textContent = snapshot?.testResult || '';
    }, 4000);
  }

  /** 命令面板里的「设置」复用顶部按钮的展开逻辑。 */
  function toggleSetup() {
    readSnapshot();
    setupRequested = !setupRequested;
    drawComposer();
    drawSetup();
  }

  /** 输入框里的 / 命令；只做本地动作，不发给模型。 */
  const COMMANDS = [
    { key: '/新', label: '新会话', hint: '清空当前对话重新开始', run: () => newSession() },
    { key: '/历史', label: '对话列表', hint: '切换、重命名或删除会话', run: () => openHistory() },
    { key: '/设置', label: '助手设置', hint: '模型、授权与本机偏好', run: () => toggleSetup() },
    { key: '/停止', label: '停止查询', hint: '取消正在进行的查询', run: () => stop() },
  ];

  function drawCommands() {
    const box = el('asst-commands');
    const input = el('asst-question');
    if (!box || !input) return;
    const text = input.value.trim();
    const show = text.startsWith('/');
    box.hidden = !show;
    if (!show) return;
    // 查询中只允许停止，避免新会话或切换把正在跑的任务弄乱。
    const list = COMMANDS.filter((item) => item.key.startsWith(text) && (!busy || item.key === '/停止'));
    box.innerHTML = list.length
      ? list.map((item, index) => `<button type="button" data-cmd="${index}">` +
          `<b>${item.key}</b><span>${item.label}</span><em>${item.hint}</em></button>`).join('')
      : '<p class="asst-commands-empty">没有这个命令</p>';
    box.querySelectorAll('button').forEach((button) => {
      button.onclick = () => {
        const item = list[Number(button.dataset.cmd)];
        el('asst-question').value = '';
        box.hidden = true;
        item.run();
      };
    });
  }

  function runCommand(text) {
    const item = COMMANDS.find((command) => command.key === text) ||
      COMMANDS.find((command) => command.key.startsWith(text));
    if (!item) { notify('没有这个命令'); return; }
    el('asst-question').value = '';
    el('asst-commands').hidden = true;
    item.run();
  }

  /**
   * 发送一句问句。generated=true 用于固定例句、卡片按钮和重试：
   * 这些文字不是用户这一轮亲手输入的原文，必须让原生层按生成来源处理。
   */
  function send(question, generated = false) {
    const text = (question ?? el('asst-question').value).trim();
    if (!text) return;
    if (!currentId) ensureSession();
    // 勾选的证据只跟这一问走；失败时也一并清掉，避免用户以为下一问还会带上。
    const evidence = pendingEvidence;
    const result = JSON.parse(evidence
      ? bridge.assistantAskWithEvidence(currentId, text, JSON.stringify(evidence))
      : generated ? bridge.assistantSuggested(currentId, text) : bridge.assistantAsk(currentId, text));
    if (result.ok === false) {
      el('asst-question').value = '';
      pendingEvidence = null;
      notify(result.error || '发送失败');
      return;
    }
    el('asst-question').value = '';
    busy = true;
    // 选中的卡行只服务接下来这一问，发出后不再指向更晚的问句。
    pendingPick = null; pendingEvidence = null;
    session = readSession(currentId);
    drawLog();
    drawComposer();
    scrollBottom();
    // 轮询最多持续 90 秒（超过助手的 60 秒总预算），避免长回答还没写完就停止刷新。
    pollDeadline = Date.now() + 90_000;
    startPolling();
  }

  /** 澄清选择：原问句加选定条件重跑，页面按普通一轮继续轮询。 */
  function choose(field, value, turnIndex) {
    if (busy || !currentId) return;
    const result = JSON.parse(bridge.assistantChoose(currentId, field, value, turnIndex));
    if (result.ok === false) {
      notify(result.error || '选择失败');
      return;
    }
    busy = true;
    pendingPick = null; pendingEvidence = null;
    session = readSession(currentId);
    drawLog();
    drawComposer();
    scrollBottom();
    pollDeadline = Date.now() + 90_000;
    startPolling();
  }

  /** 卡行选中：只把对象交给本机记下，下一句问句才真正使用它。 */
  function pick(turn, card, row) {
    if (busy || !currentId) return;
    const result = JSON.parse(bridge.assistantPick(currentId, turn, card, row));
    if (result.ok === false) {
      notify(result.error || '这个对象已变化，请重新查询');
      return;
    }
    pendingPick = { turn, card, row };
    markPick();
    drawComposer();
    el('asst-question').focus({preventScroll: true});
    notify('已选中，可以接着问');
  }

  /** 按原始卡下标标出选中行，避免过滤或重排后标记到别的行。 */
  function markPick() {
    document.querySelectorAll('#asst-log [data-pick-turn]').forEach((button) => {
      const selected = !!pendingPick && Number(button.dataset.pickTurn) === pendingPick.turn &&
        Number(button.dataset.pickCard) === pendingPick.card && Number(button.dataset.pickRow) === pendingPick.row;
      button.setAttribute('aria-pressed', String(selected));
      button.textContent = selected ? '已选' : button.dataset.idleLabel;
      button.closest('.asst-row')?.classList.toggle('is-picked', selected);
    });
  }

  /** 旧卡行打开原账单：原生层按当时的快照核对，已变化时不按新行号打开别的账。 */
  function openRow(turn, card, row, anchor) {
    if (!currentId) return;
    const result = JSON.parse(bridge.assistantOpenRow(currentId, turn, card, row));
    if (result.ok === false) {
      notify(result.error || '这笔账单已变化，请重新查询');
      return;
    }
    // 复用原有账单面板的校验：记录被删或改号时 openRecord 会拒绝并提示。
    openRecord(Number(result.id), true, anchor, () => open());
  }

  /**
   * 按次证据：先选一笔，再勾要发送的字段。
   * 只发送勾选项，只用于下一问；字段值仍由原生层从本机快照重新取。
   */
  function openEvidence(turn, cardIndex) {
    const card = session?.turns?.[turn]?.cards?.[cardIndex];
    const rows = card?.rows || [];
    if (!rows.length) return notify('这条账单已变化，请重新查询');
    const chooseRow = (index) => showEvidenceFields(turn, cardIndex, index);
    if (rows.length === 1) return chooseRow(0);
    showSheet('发哪一笔给模型解释？', `<p class="sheet-copy">只会发送你勾选的字段，仅用于下一问。</p>
      <div class="asst-starters">${rows.map((row, index) => `<button type="button" data-evidence-row="${index}">
        <i aria-hidden="true" class="fa-solid fa-receipt"></i>
        <span>${escapeHtml(row.merchant || '未填写商户')} · ${escapeHtml(money(row.amount))}</span>
        <i aria-hidden="true" class="fa-solid fa-chevron-right"></i></button>`).join('')}</div>`);
    el('sheet').querySelectorAll('[data-evidence-row]').forEach((button) => {
      button.onclick = () => chooseRow(Number(button.dataset.evidenceRow));
    });
  }

  function showEvidenceFields(turn, cardIndex, rowIndex) {
    const row = session?.turns?.[turn]?.cards?.[cardIndex]?.rows?.[rowIndex];
    if (!row) return notify('这条账单已变化，请重新查询');
    const fields = [
      ['date', '日期', row.occurredAt > 0 ? day(row.occurredAt) : ''],
      ['amount', '金额', typeof row.amount === 'number' ? money(row.amount) : ''],
      ['category', '分类', row.category || ''],
      ['merchant', '商户', row.merchant || ''],
    ].filter(([, , value]) => value);
    const address = snapshot?.baseUrl || '未配置发送地址';
    showSheet('发送这条账单？', `<p class="sheet-copy">只发送你勾选的内容，仅用于下一问。接收地址：<strong class="asst-address">${escapeHtml(address)}</strong></p>
      <div class="asst-evidence">${fields.map(([key, label, value]) => `<label class="asst-evidence-field">
        <input type="checkbox" data-evidence-field="${key}" checked><span>${label}</span><strong>${escapeHtml(value)}</strong></label>`).join('')}</div>
      <p class="muted small">备注、截图和账单编号不会发送。下一问发完即失效。</p>
      <div class="sheet-actions"><button type="button" onclick="closeSheet()">取消</button>
        <button type="button" class="primary" id="asst-evidence-send">记下这些字段</button></div>`);
    el('asst-evidence-send').onclick = () => {
      const picked = Array.from(el('sheet').querySelectorAll('[data-evidence-field]'))
        .filter((input) => input.checked).map((input) => input.dataset.evidenceField);
      if (!picked.length) return notify('请至少勾选一项');
      pendingEvidence = { turn, card: cardIndex, row: rowIndex, fields: picked };
      closeSheet();
      el('asst-question').focus({preventScroll: true});
      notify(`下一问会带上勾选的 ${picked.length} 项`);
    };
  }

  /** 失败轮重试：沿用旧问句，但按生成问句记来源，不能伪装成这一轮的手输。 */
  function retry(turnIndex) {
    if (busy) return;
    const turn = session?.turns?.[turnIndex];
    if (!turn || turn.state !== 'failed' || !turn.question) return;
    send(turn.question, true);
  }

  function stop() {
    bridge.assistantCancel();
    busy = false;
    readSnapshot();
    session = currentId ? readSession(currentId) : null;
    drawLog();
    drawComposer();
  }

  function newSession() {
    const created = JSON.parse(bridge.assistantNew());
    if (!created.ok) return;
    currentId = created.session.id;
    pendingPick = null; pendingEvidence = null;
    bridge.assistantShowSession(currentId);
    renderedTurns = 0;
    session = created.session;
    readSnapshot();
    draw();
    closeHistory();
  }

  /** 给当前会话改名；自动标题只取首句，长对话后很难认，允许用户自己起名。 */
  function renameSession() {
    if (!currentId) return;
    const current = (snapshot.sessions || []).find((item) => item.id === currentId);
    const title = String(current?.title || '').slice(0, 24);
    showSheet('重命名对话', `<input id="asst-rename-input" class="month-input" type="text" maxlength="24"
        value="${escapeHtml(title)}" placeholder="给这段对话起个名字" />
      <div class="sheet-actions">
        <button type="button" onclick="closeSheet()">取消</button>
        <button type="button" class="primary" id="asst-rename-confirm">保存</button>
      </div>`);
    const input = el('asst-rename-input');
    input.focus();
    input.select();
    const save = () => {
      const value = input.value.trim();
      if (!value) {
        notify('请输入标题');
        return;
      }
      const result = JSON.parse(bridge.assistantRename(currentId, value));
      if (result.ok === false) {
        notify(result.error || '改名失败');
        return;
      }
      closeSheet();
      readSnapshot();
      drawList();
      notify('已重命名');
    };
    el('asst-rename-confirm').onclick = save;
    input.onkeydown = (event) => {
      // 中文输入法回车用于选词，不能当成提交。
      if (event.key === 'Enter' && !event.isComposing) {
        event.preventDefault();
        save();
      }
    };
  }

  function removeSession() {
    if (!currentId) return;
    // WebView 默认不弹 confirm()，直接返回 false 会让删除永远不执行，改用应用内确认层。
    showSheet('删除这个会话？', `<p class="sheet-copy">历史卡片会一起删除。</p>
      <div class="sheet-actions">
        <button type="button" onclick="closeSheet()">取消</button>
        <button type="button" class="primary" id="asst-remove-confirm">删除</button>
      </div>`);
    el('asst-remove-confirm').onclick = () => {
      closeSheet();
      bridge.assistantDelete(currentId);
      currentId = null;
      pendingPick = null; pendingEvidence = null;
      readSnapshot();
      ensureSession();
      session = currentId ? readSession(currentId) : null;
      draw();
      closeHistory();
    };
  }

  /** 跳转统计页并按卡片实际区间重算，方便核对来源记录。 */
  function openDetail(detail) {
    if (!detail || !detail.from || !detail.through) return;
    if (typeof statsType !== 'undefined' && detail.direction) {
      statsType = detail.direction === 'INCOME' ? 'income' : 'expense';
    }
    go('stats');
    StatisticsPeriod.setCustom(detail.from, detail.through);
  }

  /** 抽屉打开前重读一次列表，避免显示过期会话。 */
  function openHistory() {
    readSnapshot();
    drawList();
    const dialog = el('asst-history');
    if (dialog && !dialog.open) dialog.showModal();
  }

  function closeHistory() {
    const dialog = el('asst-history');
    if (dialog && dialog.open) dialog.close();
  }

  function bind() {
    el('asst-send').onclick = () => send();
    el('asst-stop').onclick = stop;
    el('asst-new').onclick = newSession;
    el('asst-rename').onclick = renameSession;
    el('asst-remove').onclick = removeSession;
    el('asst-history-open').onclick = openHistory;
    el('asst-history-close').onclick = closeHistory;
    // 点遮罩关抽屉：dialog 自身是唯一的 backdrop 命中目标。
    el('asst-history').addEventListener('click', (event) => {
      if (event.target === event.currentTarget) closeHistory();
    });
    el('asst-question').addEventListener('input', drawCommands);
    el('asst-question').addEventListener('keydown', (event) => {
      if (event.key === 'Enter' && !event.shiftKey) {
        event.preventDefault();
        const text = el('asst-question').value.trim();
        // 斜杠开头只执行本地命令，不能当成查账问题发给模型。
        if (text.startsWith('/')) { runCommand(text); return; }
        if (busy) { notify('正在查询，请稍候'); return; }
        send();
      }
    });
  }

  /** 今天只显示时分，更早的补上月日，避免误读成今天的对话。 */
  function formatTime(ms) {
    const date = new Date(Number(ms));
    if (Number.isNaN(date.getTime())) return '';
    const pad = (value) => String(value).padStart(2, '0');
    const clock = `${pad(date.getHours())}:${pad(date.getMinutes())}`;
    const now = new Date();
    const sameDay = date.getFullYear() === now.getFullYear() && date.getMonth() === now.getMonth() &&
      date.getDate() === now.getDate();
    return sameDay ? clock : `${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${clock}`;
  }

  function escapeHtml(value) {
    return String(value ?? '').replace(/[&<>"']/g, (ch) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]));
  }

  return { open, close, bind };
})();
