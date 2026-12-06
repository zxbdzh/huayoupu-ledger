/* 金额算式：支持 + - × ÷ 的简单计算，供记账键盘和账单详情计算器共用。 */
const AmountExpression = (() => {
  const MAX = 99999999.99;
  // 统一运算符和标点，避免全角字符导致解析失败。
  const normalize = text => String(text ?? '').replace(/[×xX]/g, '*').replace(/[÷]/g, '/').replace(/[，,]/g, '').replace(/\s+/g, '');
  const SEGMENT = /[+\-*/]/;

  // 求值失败返回 null，交给调用方提示；成功返回四舍五入到分的正数。
  function evaluate(text) {
    const source = normalize(text);
    if (!source) return null;
    if (!/^\d+(?:\.\d{1,2})?(?:[+\-*/]\d+(?:\.\d{1,2})?)*$/.test(source)) return null;
    let total = 0;
    let sign = 1;
    for (const term of source.split(/([+\-])/)) {
      if (term === '+' || term === '-') {
        sign = term === '+' ? 1 : -1;
        continue;
      }
      if (!term) return null;
      const parts = term.split(/([*/])/);
      let value = Number(parts[0]);
      for (let index = 1; index < parts.length; index += 2) {
        const next = Number(parts[index + 1]);
        if (!Number.isFinite(next)) return null;
        if (parts[index] === '*') value *= next;
        else {
          if (next === 0) return null;
          value /= next;
        }
      }
      total += sign * value;
      sign = 1;
    }
    if (!Number.isFinite(total) || total <= 0 || total > MAX) return null;
    return Math.round(total * 100) / 100;
  }

  // 按下键盘键后返回新表达式；运算符替换末尾运算符，数字受每段两位小数限制。
  function append(value, key) {
    let text = String(value || '');
    if (key === 'backspace') return text.slice(0, -1);
    if (key === '+' || key === '-' || key === '*' || key === '/') {
      if (!text) return text;
      if (/[+\-*/]$/.test(text)) return text.slice(0, -1) + key;
      if (text.endsWith('.')) return text.slice(0, -1) + key;
      return text + key;
    }
    if (key === '.') {
      const tail = text.split(SEGMENT).pop();
      if (tail.includes('.')) return text;
      return (tail ? text : text + '0') + '.';
    }
    if (/^\d+$/.test(key)) {
      let next = text;
      for (const digit of key) {
        const tail = next.split(SEGMENT).pop();
        if (tail.includes('.') && tail.split('.')[1].length >= 2) break;
        if (tail === '0') next = next.slice(0, -1) + digit;
        else next += digit;
      }
      return next;
    }
    return text;
  }

  return { evaluate, append };
})();
