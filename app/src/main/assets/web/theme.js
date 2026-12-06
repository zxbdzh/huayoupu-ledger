/* 外观主题：浅色 / 深色 / 跟随系统。状态存 localStorage，系统主题变化时实时跟随。 */
window.Theme = (() => {
  const KEY = 'huayoupu-theme';
  const media = window.matchMedia('(prefers-color-scheme: dark)');
  const labels = { light: '浅色', dark: '深色', system: '跟随系统' };
  let mode = 'system';
  // WebView 的 prefers-color-scheme 跟随应用主题而不是系统设置，靠它判断「跟随系统」会一直拿到浅色；
  // 原生桥直接读系统夜间模式，作为首选来源。
  function systemDark() {
    try {
      const value = window.LedgerNative?.systemDark?.();
      if (typeof value === 'boolean') return value;
    } catch (_) {}
    return media.matches;
  }
  const resolved = () => (mode === 'system' ? (systemDark() ? 'dark' : 'light') : mode);
  function syncNative() {
    // 通知原生同步 WebView 背景与系统栏图标明暗；浏览器预览时没有桥接，忽略。
    try { window.LedgerNative?.applyTheme?.(resolved() === 'dark'); } catch (_) {}
  }
  function apply() {
    const value = resolved();
    document.documentElement.dataset.theme = value;
    document.documentElement.style.colorScheme = value;
    syncNative();
    // 统计图表的扇区颜色是 JS 内联的，切主题不会自动跟随；统计页已渲染时重绘一次。
    try { if (typeof drawStats === 'function' && document.querySelector('#stats.mobile-active')) drawStats(); } catch (_) {}
  }
  function syncEntry() {
    const entry = document.getElementById('theme-entry-state');
    if (entry) entry.textContent = labels[mode];
  }
  function set(next) {
    mode = labels[next] ? next : 'system';
    try { localStorage.setItem(KEY, mode); } catch (_) {}
    apply();
    syncEntry();
  }
  function choose() {
    showSheet('外观', ['system', 'light', 'dark'].map(value =>
      `<button class="sheet-row" type="button" data-theme-choice="${value}"><span><b>${labels[value]}</b></span>${mode === value ? '<span class="chevron" aria-hidden="true">✓</span>' : ''}</button>`
    ).join(''));
    document.querySelectorAll('[data-theme-choice]').forEach(button => {
      button.onclick = () => { set(button.dataset.themeChoice); closeSheet(); };
    });
  }
  function load() {
    try {
      const saved = localStorage.getItem(KEY);
      mode = labels[saved] ? saved : 'system';
    } catch (_) {}
    apply();
    // 脚本在 head 中执行，此时设置项还没解析出来，等 DOM 就绪再回填。
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', syncEntry, { once: true });
    else syncEntry();
  }
  media.addEventListener?.('change', () => { if (mode === 'system') apply(); });
  load();
  // 系统切换深浅色时由原生调用；只有「跟随系统」需要响应。
  function systemChanged() { if (mode === 'system') apply(); }
  return { choose, systemChanged };
})();
