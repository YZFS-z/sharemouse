/* MobiPad 公共工具：DOM、参数、剪贴板、提示、WebSocket 客户端 */
(function (global) {
  'use strict';

  const $ = (sel, root = document) => root.querySelector(sel);
  const $$ = (sel, root = document) => Array.from(root.querySelectorAll(sel));

  function param(key) {
    return new URLSearchParams(location.search).get(key);
  }

  function vibrate(ms) {
    try { if (navigator.vibrate) navigator.vibrate(ms); } catch (e) { /* noop */ }
  }

  // 不用 async/await：兼容 Android 7 WebView（Chrome 51）
  function copy(text) {
    return new Promise(function (resolve) {
      try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(text).then(
            function () { resolve(true); },
            function () { resolve(legacyCopy(text)); });
          return;
        }
      } catch (e) { /* 走兜底 */ }
      resolve(legacyCopy(text));
    });
  }

  function legacyCopy(text) {
    try {
      var ta = document.createElement('textarea');
      ta.value = text;
      ta.style.position = 'fixed';
      ta.style.opacity = '0';
      document.body.appendChild(ta);
      ta.select();
      var ok = document.execCommand('copy');
      ta.remove();
      return ok;
    } catch (e2) { return false; }
  }

  function toast(msg, type = 'info') {
    let box = $('#toastBox');
    if (!box) {
      box = document.createElement('div');
      box.id = 'toastBox';
      box.className = 'toast-box';
      document.body.appendChild(box);
    }
    const el = document.createElement('div');
    el.className = 'toast toast--' + type;
    el.textContent = msg;
    box.appendChild(el);
    setTimeout(() => {
      el.classList.add('is-out');
      setTimeout(() => el.remove(), 300);
    }, 2600);
  }

  function fmtMs(ms) {
    if (ms === null || ms === undefined) return '--';
    return Math.round(ms) + ' ms';
  }

  /** 带自动重连的 WebSocket 客户端 */
  class WSClient {
    constructor(opts) {
      this.opts = opts || {};
      this.ws = null;
      this.closed = false;
      this.retry = 0;
      this.timer = null;
    }
    connect() {
      if (this.closed) return;
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      const url = proto + '//' + location.host + '/ws';
      this._status('connecting');
      let ws;
      try { ws = new WebSocket(url); } catch (e) { this._schedule(); return; }
      this.ws = ws;
      ws.onopen = () => {
        this.retry = 0;
        this._status('online');
        if (this.opts.onOpen) this.opts.onOpen(this);
      };
      ws.onmessage = (ev) => {
        let msg;
        try { msg = JSON.parse(ev.data); } catch (e) { return; }
        if (this.opts.onMessage) this.opts.onMessage(msg, this);
      };
      ws.onclose = () => {
        this._status('offline');
        if (this.opts.onClose) this.opts.onClose(this);
        if (!this.closed) this._schedule();
      };
      ws.onerror = () => { /* onclose 兜底 */ };
    }
    _schedule() {
      const delay = Math.min(5000, Math.round(500 * Math.pow(1.6, this.retry++)));
      clearTimeout(this.timer);
      this.timer = setTimeout(() => this.connect(), delay);
    }
    _status(s) {
      if (this.opts.onStatus) this.opts.onStatus(s);
    }
    send(obj) {
      if (this.ws && this.ws.readyState === WebSocket.OPEN) {
        try { this.ws.send(JSON.stringify(obj)); return true; } catch (e) { return false; }
      }
      return false;
    }
    close() {
      this.closed = true;
      clearTimeout(this.timer);
      if (this.ws) { try { this.ws.close(); } catch (e) { /* noop */ } }
    }
  }

  global.MP = { $, $$, param, vibrate, copy, toast, fmtMs, WSClient };
})(window);
