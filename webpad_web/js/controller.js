/* ShareMouse 网页端：手柄 + 触控板，共用一条 WebSocket
 *
 * 手柄视图沿用 MobiPad 的 {type:"input", state:{axes,buttons}} 协议；
 * 触控板视图直接发 ShareMouse 原生消息 {t:"mm"/"m"/"w"/"vk"/"text"}，
 * 服务端 webpad.py 两种都认，统一喂进同一个手柄位的 GamepadMapper。
 */
(function () {
  'use strict';
  const { $, $$, param, vibrate, toast } = MP;

  // 二维码带 t=<连接码>；存一份到 localStorage，这样从主屏幕（PWA）
  // 启动时没有查询串也能连上。电脑端换了连接码就重新扫一次码即可。
  let savedToken = '';
  try { savedToken = localStorage.getItem('sm_token') || ''; } catch (e) { /* noop */ }
  const urlToken = (param('t') || '').toUpperCase();
  if (urlToken) {
    try { localStorage.setItem('sm_token', urlToken); } catch (e) { /* noop */ }
  }
  const TOKEN = urlToken || savedToken.toUpperCase();
  let joined = false;
  let MY_INDEX = 0;
  let mode = 'pad';
  // joined 里带 target:"phone" 表示服务端跑在被控手机上（手机控制手机），
  // 否则是电脑上的 ShareMouse.exe。两种场景只有文案不同，协议完全一样。
  let HOST_LABEL = '设备';

  const pad = $('#pad');
  const overlay = $('#overlay');
  const ovTitle = $('#ovTitle');
  const ovDesc = $('#ovDesc');
  const ovBtn = $('#ovBtn');
  const ovSpinner = $('#ovSpinner');
  const statusPill = $('#statusPill');

  function setStatus(kind, text) {
    statusPill.innerHTML = '<i class="dot dot--' + kind + '"></i><span>' + text + '</span>';
  }
  function showOverlay(title, desc, spinner, btn) {
    ovTitle.textContent = title;
    ovDesc.textContent = desc;
    ovSpinner.style.display = spinner ? '' : 'none';
    ovBtn.style.display = btn ? '' : 'none';
    overlay.classList.remove('is-hidden');
  }

  const NET = new MP.WSClient({
    onOpen(c) {
      setStatus('connecting', '连接中');
      c.send({ type: 'join', role: 'controller', token: TOKEN, name: '网页手柄' });
    },
    onStatus(s) {
      if (s === 'connecting' && !joined) setStatus('connecting', '连接中');
      if (s === 'offline') {
        setStatus('offline', '已断开');
        $('#hostState').textContent = '连接断开，正在自动重连…';
      }
    },
    onMessage(msg, c) {
      switch (msg.type) {
        case 'joined':
          joined = true;
          MY_INDEX = msg.index;
          HOST_LABEL = (msg.target === 'phone') ? '手机' : '电脑';
          $('#playerBadge').textContent = msg.index + '号';
          $('#roomText').textContent = HOST_LABEL;
          $('#nameText').textContent = msg.name;
          $('#hintText').textContent = '摇杆与按键实时注入' + HOST_LABEL;
          pad.style.setProperty('--pc', msg.color);
          setStatus('online', '已连接');
          $('#hostState').innerHTML = '<span class="live">● ' + HOST_LABEL
            + '在线，开始控制</span>';
          overlay.classList.add('is-hidden');
          toast('已连接 · ' + msg.index + ' 号手柄', 'ok');
          break;
        case 'host_state':
          $('#hostState').innerHTML = msg.online
            ? '<span class="live">● ' + HOST_LABEL + '在线，开始控制</span>'
            : HOST_LABEL + '已离线，等待重新连接…';
          break;
        case 'pong':
          $('#rttText').textContent = Math.max(0, Date.now() - (msg.t || Date.now())) + ' ms';
          break;
        case 'renamed':
          $('#nameText').textContent = msg.name;
          break;
        case 'kicked':
          showOverlay('已被移出', msg.message || '连接结束', false, true);
          c.close();
          break;
        case 'error':
          showOverlay('无法连接', msg.message || '连接失败', false, true);
          c.close();
          break;
        default:
          break;
      }
    },
  });

  /* ---------------------------- 手柄输入状态 ---------------------------- */
  const KEYS = ['a', 'b', 'x', 'y', 'up', 'down', 'left', 'right',
                'l1', 'l2', 'r1', 'r2', 'start', 'select', 'home'];
  const buttons = {};
  KEYS.forEach(k => { buttons[k] = 0; });
  const axes = { lx: 0, ly: 0, rx: 0, ry: 0 };
  // 快速点击时按下→松开可能落在同一个 16ms 发送窗口内，整次点击会被省略。
  // 这里给按钮做「边沿即时发 + 最短按压时长」，保证被控端一定看见一次完整的按下。
  // 90ms 而不是 55ms：被控端把一批触摸沿事件排进 su shell 队列后可能要几十 ms
  // 才真正落地，按压太短会在游戏采样前就抬起，表现就是「按好几次才接收一次」。
  const MIN_HOLD_MS = 90;
  const upTimers = new Map();
  const downAt = new Map();

  function resetAll() {
    KEYS.forEach(k => { buttons[k] = 0; });
    upTimers.forEach(t => clearTimeout(t));
    upTimers.clear(); downAt.clear();
    $$('[data-btn]').forEach(b => b.classList.remove('is-down'));
    resetStick(stickL, 'l');
    resetStick(stickR, 'r');
  }

  $$('[data-btn]').forEach(btn => {
    const key = btn.dataset.btn;
    const release = () => {
      buttons[key] = 0;
      btn.classList.remove('is-down');
      sendInputNow();               // 松开沿也立即发，别等节流
    };
    const down = (e) => {
      e.preventDefault();
      if (upTimers.has(key)) {
        // 上一次点击的「松开」还压在最短按压定时器里。旧实现在这里看到
        // buttons[key] 仍是 1 就直接 return，连按的第二次点击会被整个吞掉
        //（被控端只看见一次长按）。先同步补发一帧完整抬起，再造新的按下沿。
        clearTimeout(upTimers.get(key)); upTimers.delete(key);
        buttons[key] = 0;
        sendInputNow();
      } else if (buttons[key]) {
        return;                 // 手指确实还按着，忽略重复的 pointerdown
      }
      buttons[key] = 1;
      downAt.set(key, Date.now());
      btn.classList.add('is-down');
      vibrate(9);
      try { btn.setPointerCapture(e.pointerId); } catch (err) { /* noop */ }
      sendInputNow();               // 按下沿立即发
    };
    const up = (e) => {
      e.preventDefault();
      if (!buttons[key]) return;
      const wait = Math.max(0, MIN_HOLD_MS - (Date.now() - (downAt.get(key) || 0)));
      if (upTimers.has(key)) clearTimeout(upTimers.get(key));
      const t = setTimeout(() => { upTimers.delete(key); release(); }, wait);
      upTimers.set(key, t);
    };
    btn.addEventListener('pointerdown', down);
    btn.addEventListener('pointerup', up);
    btn.addEventListener('pointercancel', up);
    btn.addEventListener('lostpointercapture', up);
    btn.addEventListener('contextmenu', e => e.preventDefault());
  });

  const stickL = $('#stickL');
  const stickR = $('#stickR');

  function makeStick(el, prefix) {
    const base = $('.stick__base', el);
    const knob = $('.stick__knob', el);
    let active = null;
    function move(e) {
      const r = base.getBoundingClientRect();
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const max = r.width * 0.36;
      let dx = e.clientX - cx, dy = e.clientY - cy;
      const d = Math.hypot(dx, dy);
      if (d > max) { dx = dx / d * max; dy = dy / d * max; }
      axes[prefix + 'x'] = Math.round(dx / max * 1000) / 1000;
      axes[prefix + 'y'] = Math.round(dy / max * 1000) / 1000;
      knob.style.transform = 'translate(' + dx + 'px,' + dy + 'px)';
    }
    el.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      active = e.pointerId;
      try { el.setPointerCapture(e.pointerId); } catch (err) { /* noop */ }
      el.classList.add('is-active');
      move(e);
      vibrate(8);
    });
    el.addEventListener('pointermove', (e) => { if (e.pointerId === active) move(e); });
    const end = (e) => {
      if (active !== null && e.pointerId !== active) return;
      active = null;
      resetStick(el, prefix);
    };
    ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(t => el.addEventListener(t, end));
  }
  function resetStick(el, prefix) {
    axes[prefix + 'x'] = 0;
    axes[prefix + 'y'] = 0;
    const knob = $('.stick__knob', el);
    if (knob) knob.style.transform = 'translate(0px,0px)';
    el.classList.remove('is-active');
  }
  makeStick(stickL, 'l');
  makeStick(stickR, 'r');

  /* ---------------------------- 网络 ---------------------------- */
  if (!TOKEN) {
    showOverlay('缺少连接码', '请用手机相机扫描被控设备上的二维码打开本页', false, true);
  }
  NET.connect();
  setInterval(() => { if (joined) NET.send({ type: 'ping', t: Date.now() }); }, 2000);

  let lastSig = '';
  let lastSend = 0;
  function currentSig() {
    return axes.lx + ',' + axes.ly + ',' + axes.rx + ',' + axes.ry + '|' +
      KEYS.filter(k => buttons[k]).join(',');
  }
  /** 立即下发当前完整状态（绕过 16ms 节流），用于按钮按下/松开的边沿。 */
  function sendInputNow() {
    if (mode !== 'pad' || !joined) return;
    const state = {
      axes: { lx: axes.lx, ly: axes.ly, rx: axes.rx, ry: axes.ry },
      buttons: Object.assign({}, buttons),
    };
    if (NET.send({ type: 'input', state: state, ts: Date.now() })) {
      lastSig = currentSig();
      lastSend = performance.now();
    }
  }
  function sendZeroState() {
    NET.send({
      type: 'input',
      state: {
        axes: { lx: 0, ly: 0, rx: 0, ry: 0 },
        buttons: Object.keys(buttons).reduce((o, k) => { o[k] = 0; return o; }, {}),
      },
      ts: Date.now(),
    });
  }

  // 手柄输入：状态变化即时发（>=16ms），静止 25ms 保活（40Hz）。
  // 早期用 100ms 保活，摇杆位置只有 10Hz 更新，游戏里推摇杆就是一跳一跳；
  // 被控端另有本地 60Hz 触摸心跳维持 ACTION_MOVE 流，这里只负责把最新
  // 摇杆坐标尽快送过去。JSON 很小，40Hz 对局域网 WS 没有压力。
  // 切到触控板后不再发手柄状态（切走前已发过全零）。
  const KEEPALIVE_MS = 25;
  function loop() {
    if (mode === 'pad' && joined) {
      const now = performance.now();
      if ((currentSig() !== lastSig && now - lastSend >= 16) || now - lastSend >= KEEPALIVE_MS) {
        sendInputNow();
      }
    }
    requestAnimationFrame(loop);
  }
  requestAnimationFrame(loop);

  /* ---------------------------- 触控板 / 键盘 ---------------------------- */
  const touchArea = $('#touchArea');
  const pointers = new Map();
  const SPEED = 1.25;
  let accDx = 0, accDy = 0, wheelAcc = 0, lastMoveSend = 0;
  let tapId = null, longTimer = null;
  const sticky = new Set();

  function flushMove() {
    if (accDx || accDy) {
      NET.send({ t: 'mm', dx: Math.round(accDx), dy: Math.round(accDy) });
      accDx = 0; accDy = 0;
    }
    lastMoveSend = performance.now();
  }
  function clearLong() { clearTimeout(longTimer); longTimer = null; }

  touchArea.addEventListener('pointerdown', (e) => {
    e.preventDefault();
    try { touchArea.setPointerCapture(e.pointerId); } catch (err) { /* noop */ }
    pointers.set(e.pointerId, { x: e.clientX, y: e.clientY, t: Date.now(), moved: 0 });
    touchArea.classList.add('is-active');
    if (pointers.size === 1) {
      tapId = e.pointerId;
      clearLong();
      longTimer = setTimeout(() => {
        if (tapId === e.pointerId && pointers.size === 1) {
          const p = pointers.get(e.pointerId);
          if (p && p.moved < 8) {
            NET.send({ t: 'm', b: 2, d: true });
            NET.send({ t: 'm', b: 2, d: false });
            vibrate(18);
            tapId = null;
          }
        }
      }, 550);
    } else {
      tapId = null; clearLong();
    }
  });

  touchArea.addEventListener('pointermove', (e) => {
    const p = pointers.get(e.pointerId);
    if (!p) return;
    e.preventDefault();
    const dx = e.clientX - p.x, dy = e.clientY - p.y;
    p.x = e.clientX; p.y = e.clientY;
    p.moved += Math.abs(dx) + Math.abs(dy);
    if (p.moved > 8) { tapId = null; clearLong(); }
    if (pointers.size >= 2) {
      tapId = null; clearLong();
      wheelAcc += dy;
      if (Math.abs(wheelAcc) > 26) {
        NET.send({ t: 'w', d: wheelAcc > 0 ? -120 : 120, h: false });
        wheelAcc = 0;
      }
    } else {
      accDx += dx * SPEED; accDy += dy * SPEED;
      if (performance.now() - lastMoveSend >= 16) flushMove();
    }
  });

  function endPointer(e) {
    const p = pointers.get(e.pointerId);
    if (!p) return;
    pointers.delete(e.pointerId);
    clearLong();
    if (tapId === e.pointerId && pointers.size === 0 &&
        p.moved < 8 && Date.now() - p.t < 400) {
      NET.send({ t: 'm', b: 0, d: true });
      NET.send({ t: 'm', b: 0, d: false });
    }
    if (e.pointerId === tapId) tapId = null;
    flushMove();
    if (pointers.size === 0) touchArea.classList.remove('is-active');
  }
  ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(t =>
    touchArea.addEventListener(t, endPointer));

  $$('.mouse-btn').forEach(b => {
    const mb = +b.dataset.mb;
    b.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      try { b.setPointerCapture(e.pointerId); } catch (err) { /* noop */ }
      NET.send({ t: 'm', b: mb, d: true });
      b.classList.add('is-down');
    });
    const up = () => {
      NET.send({ t: 'm', b: mb, d: false });
      b.classList.remove('is-down');
    };
    ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(t =>
      b.addEventListener(t, up));
  });

  function releaseSticky() {
    sticky.forEach(v => NET.send({ t: 'vk', v: v, u: true }));
    sticky.clear();
    $$('.key--mod').forEach(k => k.classList.remove('is-sticky'));
  }
  $$('.key').forEach(k => {
    const vk = +k.dataset.vk;
    const isMod = k.classList.contains('key--mod');
    k.addEventListener('pointerdown', (e) => {
      e.preventDefault();
      if (isMod) {
        if (sticky.has(vk)) {
          sticky.delete(vk);
          k.classList.remove('is-sticky');
          NET.send({ t: 'vk', v: vk, u: true });
        } else {
          sticky.add(vk);
          k.classList.add('is-sticky');
          NET.send({ t: 'vk', v: vk, u: false });
        }
      } else {
        NET.send({ t: 'vk', v: vk, u: false });
        k.classList.add('is-down');
      }
    });
    const up = () => {
      if (!isMod) {
        NET.send({ t: 'vk', v: vk, u: true });
        k.classList.remove('is-down');
        releaseSticky();   // 组合键用完自动松，不让修饰键卡住
      }
    };
    ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(t =>
      k.addEventListener(t, up));
  });

  $('#btnSendText').addEventListener('click', () => {
    const el = $('#textInput');
    const v = el.value;
    if (v) { NET.send({ t: 'text', v: v }); el.value = ''; el.blur(); }
  });
  $('#textInput').addEventListener('keydown', (e) => {
    if (e.key === 'Enter') { e.preventDefault(); $('#btnSendText').click(); }
  });

  /* ---------------------------- 视图切换 ---------------------------- */
  const tip = $('#rotateTip');
  function checkRotate() {
    if (mode === 'pad' && matchMedia('(orientation: portrait)').matches &&
        innerWidth < 860) tip.classList.add('is-on');
    else tip.classList.remove('is-on');
  }
  function setMode(next) {
    if (mode === next) return;
    // 切走之前把两边的按住状态全部释放，避免"按键卡住"
    resetAll();
    if (joined) sendZeroState();
    releaseSticky();
    pointers.clear();
    accDx = accDy = wheelAcc = 0;
    tapId = null; clearLong();
    mode = next;
    $('#viewPad').hidden = (mode !== 'pad');
    $('#viewTouch').hidden = (mode !== 'touch');
    $('#btnMode').textContent = (mode === 'pad') ? '⌨' : '🕹';
    $('#btnMode').title = (mode === 'pad') ? '切换到触控板 / 键盘' : '切换到游戏手柄';
    $('#nameText').textContent = (mode === 'pad' ? '手柄 ' : '触控板 ') + (MY_INDEX || '?');
    checkRotate();
  }
  $('#btnMode').addEventListener('click', () => setMode(mode === 'pad' ? 'touch' : 'pad'));

  /* ---------------------------- 其它 ---------------------------- */
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) { resetAll(); if (joined) sendZeroState(); releaseSticky(); }
  });
  window.addEventListener('blur', () => { resetAll(); if (joined) sendZeroState(); });

  $('#btnExit').addEventListener('click', () => {
    NET.close();
    showOverlay('已断开', '刷新页面或重新扫码即可再次连接', false, true);
  });
  ovBtn.addEventListener('click', () => location.reload());

  checkRotate();
  window.addEventListener('orientationchange', checkRotate);
  $('#btnIgnoreRotate').addEventListener('click', () => tip.classList.remove('is-on'));

  document.addEventListener('gesturestart', e => e.preventDefault());
  document.addEventListener('dblclick', e => e.preventDefault());
})();
