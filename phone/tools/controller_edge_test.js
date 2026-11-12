/* 桌面 Node 自测：验证网页手柄「快速点击」不会整帧丢失。
 *
 * 背景：旧 loop() 有 >=16ms 节流，若 pointerdown 与 pointerup 落在同一
 * 节流窗口，sig 变出去又变回来，lastSig 没更新 → 这一帧根本不发，
 * 被控端完全看不到这次按键（盖世游戏里点 ABXY 没反应的另一个根因）。
 * 现在按钮按下/松开都走 sendInputNow() 立即发，并有 90ms 最短按压；
 * 连按时若上一次的松开还压在定时器里，会先补发一帧抬起再发新的按下沿。
 *
 * 运行：node controller_edge_test.js
 */
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const sent = [];
const btnHandlers = [];

function el(extra) {
  const e = {
    dataset: {}, _ev: {},
    classList: { add() {}, remove() {}, contains() { return false; } },
    style: { setProperty() {}, transform: '', display: '' },
    textContent: '', innerHTML: '', hidden: false, value: '', title: '',
    addEventListener(t, f) { (this._ev[t] = this._ev[t] || []).push(f); },
    setPointerCapture() {}, releasePointerCapture() {},
    getBoundingClientRect() { return { left: 0, top: 0, width: 100, height: 100 }; },
    focus() {}, blur() {}, click() {},
  };
  return Object.assign(e, extra || {});
}

const nodes = {};
function get(sel) {
  if (!nodes[sel]) nodes[sel] = el();
  return nodes[sel];
}
// 手柄按钮：给 a 键装上真实事件回调
const btnA = el({ dataset: { btn: 'a' } });
btnA.addEventListener = function (t, f) {
  (this._ev[t] = this._ev[t] || []).push(f);
  btnHandlers.push({ type: t, fn: f });
};

class WSClient {
  constructor(opts) { this.opts = opts; }
  connect() { sandbox.__ws = this; this.opts.onOpen && this.opts.onOpen(this); }
  send(msg) { sent.push(msg); return true; }
  close() {}
}

const MP = {
  $: (s, root) => (s === '.stick__base' || s === '.stick__knob') ? el() : get(s),
  $$: (s) => {
    if (s === '[data-btn]') return [btnA];
    return [];
  },
  param: (k) => (k === 't' ? 'ABC123' : ''),
  vibrate() {}, toast() {}, WSClient,
};

const sandbox = {
  MP, console, Date, Math, performance: { now: () => Date.now() },
  requestAnimationFrame() {}, setInterval() {}, setTimeout, clearTimeout,
  localStorage: { getItem: () => '', setItem() {} },
  matchMedia: () => ({ matches: false }),
  innerWidth: 500, document: {
    querySelector: get, querySelectorAll: () => [],
    addEventListener() {}, hidden: false,
  },
  window: { addEventListener() {} },
  location: { reload() {} },
};
sandbox.globalThis = sandbox;

const src = fs.readFileSync(
  path.join(__dirname, '../../webpad_web/js/controller.js'), 'utf8');
vm.runInNewContext(src, sandbox, { filename: 'controller.js' });

// 模拟 join 成功，否则 sendInputNow 会因 !joined 直接返回
const inst = sandbox.__ws;
if (!inst) throw new Error('WSClient.connect 没被调用');
inst.opts.onMessage(
  { type: 'joined', index: 1, target: 'phone', name: 'test' }, inst);

function fire(type, e) {
  btnHandlers.filter(h => h.type === type).forEach(h => h.fn(e));
}
function padFrames() { return sent.filter(m => m.type === 'input'); }

let pass = 0, fail = 0;
function check(name, ok, detail) {
  if (ok) { pass++; console.log('  ok   ' + name); }
  else { fail++; console.log('  FAIL ' + name + (detail ? '  -- ' + detail : '')); }
}

// 极速点击：按下后 5ms 就松开（远小于旧的 16ms 节流窗口）
fire('pointerdown', { preventDefault() {}, pointerId: 1 });
setTimeout(() => {
  fire('pointerup', { preventDefault() {}, pointerId: 1 });
  setTimeout(() => {
    const frames = padFrames();
    const downFrames = frames.filter(f => f.state && f.state.buttons && f.state.buttons.a === 1);
    const upFrames = frames.filter(f => f.state && f.state.buttons && f.state.buttons.a === 0);
    check('快速点击：发出了按下沿 (a=1)', downFrames.length >= 1, JSON.stringify(frames));
    check('快速点击：发出了松开沿 (a=0)', upFrames.length >= 1, JSON.stringify(frames));
    check('按下沿在松开沿之前',
      downFrames.length && upFrames.length &&
      frames.indexOf(downFrames[0]) < frames.indexOf(upFrames[upFrames.length - 1]),
      JSON.stringify(frames));
    check('总帧数 >= 2（旧实现会是 0）', frames.length >= 2, 'frames=' + frames.length);

    // 连按：第一次松开还压在最短按压定时器里就立刻再按一次。
    // 旧实现 down() 看到 buttons[key] 仍是 1 会直接 return，第二次点击整帧丢失。
    sent.length = 0;
    const ev = { preventDefault() {}, pointerId: 2 };
    fire('pointerdown', ev);
    fire('pointerup', ev);
    fire('pointerdown', ev);      // timer 未到期 → 应先补发抬起帧，再造按下沿
    fire('pointerup', ev);
    setTimeout(() => {
      const f2 = padFrames();
      const d2 = f2.filter(f => f.state && f.state.buttons && f.state.buttons.a === 1);
      const u2 = f2.filter(f => f.state && f.state.buttons && f.state.buttons.a === 0);
      check('连按：两次点击各产生一次按下沿', d2.length >= 2, JSON.stringify(f2));
      check('连按：两次按下沿之间夹着抬起帧',
        d2.length >= 2 && u2.length >= 1 &&
        f2.indexOf(d2[0]) < f2.indexOf(u2[0]) &&
        f2.indexOf(u2[0]) < f2.indexOf(d2[1]), JSON.stringify(f2));
      console.log('\n结果：' + pass + ' 通过 / ' + fail + ' 失败');
      process.exit(fail > 0 ? 1 : 0);
    }, 130);
  }, 90);
}, 5);
