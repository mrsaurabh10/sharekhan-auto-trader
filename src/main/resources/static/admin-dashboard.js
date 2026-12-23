// admin-dashboard.js - full implementation
// Updated at 2025-01-13T12:55:00Z to show both Option LTP and Spot LTP
(function () {
  'use strict';

  const logoutForm = document.getElementById('adminLogoutForm');
  if (logoutForm) logoutForm.addEventListener('submit', async function (event) {
    event.preventDefault();
    const button = logoutForm.querySelector('button');
    const error = document.getElementById('adminLogoutError');
    button.disabled = true;
    error.hidden = true;
    try {
      const response = await fetch('/api/auth/csrf-token', {credentials: 'same-origin', headers: {Accept: 'application/json'}});
      if (!response.ok) throw new Error('CSRF unavailable');
      const csrf = await response.json();
      if (!csrf.token || !csrf.parameter) throw new Error('CSRF missing');
      const input = document.createElement('input');
      input.type = 'hidden'; input.name = csrf.parameter; input.value = csrf.token;
      logoutForm.appendChild(input);
      HTMLFormElement.prototype.submit.call(logoutForm);
    } catch (e) {
      error.textContent = 'Unable to sign out. Please try again.';
      error.hidden = false;
      button.disabled = false;
    }
  });

  const LIVE_PNL_STATUSES = new Set(['EXECUTED', 'EXIT_ORDER_PLACED', 'TARGET_ORDER_PLACED']);

  let currentRequestPage = 0;
  const requestPageSize = 10;
  let requestLoadSeq = 0;
  let currentExecPage = 0;
  const execPageSize = 10;
  let execLoadSeq = 0;
  let executionSourcesLoadSeq = 0;
  let pnlSummaryLoadSeq = 0;
  let dayPnlSummaryState = { userId: null, scope: null, marketDate: null, openTrades: [], bookedPnl: null, runningPnl: null };
  window.currentSession = null;
  window.isAdminSession = false;

  // --- Utilities ---
  async function loadCurrentSession() {
    try {
      const session = await fetchJson('/api/user/me');
      window.currentSession = session || {};
      window.isAdminSession = !!(session && session.admin);
      return window.currentSession;
    } catch (e) {
      window.currentSession = {};
      window.isAdminSession = false;
      return window.currentSession;
    }
  }

  function applySessionMode() {
    const isAdmin = !!window.isAdminSession;
    const title = document.getElementById('dashboardTitle');
    if (title) title.innerText = isAdmin ? 'Admin Dashboard' : 'Trading Dashboard';
    const usersList = document.querySelector('.users-list');
    const content = document.querySelector('.content');
    if (usersList) usersList.style.display = isAdmin ? 'block' : 'none';
    document.body.classList.toggle('admin-mode',isAdmin);
    if (content) content.style.removeProperty('margin-left');
    const triggerAllBtn = document.getElementById('triggerForAllUsersBtn');
    if (triggerAllBtn) triggerAllBtn.style.display = isAdmin ? 'inline-block' : 'none';
    const scriptMasterPanel = document.getElementById('scriptMasterPanel');
    if (scriptMasterPanel) scriptMasterPanel.style.display = isAdmin ? 'block' : 'none';
    const placeOrderHeading = document.querySelector('#placeOrderPanel h4');
    if (placeOrderHeading) placeOrderHeading.innerText = 'Trading workspace';
  }

  function brokerListUrl(userId) {
    return window.isAdminSession
      ? '/admin/app-users/' + encodeURIComponent(userId) + '/brokers'
      : '/api/user/brokers';
  }

  function brokerDetailUrl(id) {
    return window.isAdminSession
      ? '/admin/brokers/' + encodeURIComponent(id)
      : '/api/user/brokers/' + encodeURIComponent(id);
  }

  function configListUrl(userId) {
    return window.isAdminSession
      ? '/admin/app-users/' + encodeURIComponent(userId) + '/configs'
      : '/api/user/configs';
  }

  function configDetailUrl(userId, configId) {
    return window.isAdminSession
      ? '/admin/app-users/' + encodeURIComponent(userId) + '/configs/' + encodeURIComponent(configId)
      : '/api/user/configs/' + encodeURIComponent(configId);
  }

  async function ensureCsrf() {
    const meta = document.querySelector('meta[name="_csrf"]');
    if (meta && meta.getAttribute('content')) return;
    try {
      const res = await fetch('/api/auth/csrf-token', { credentials: 'include' });
      if (!res.ok) return;
      const body = await res.json().catch(() => null);
      if (!body || !body.token) return;
      const set = (n, v) => {
        let m = document.querySelector('meta[name="' + n + '"]');
        if (!m) { m = document.createElement('meta'); m.setAttribute('name', n); document.head.appendChild(m); }
        m.setAttribute('content', v);
      };
      set('_csrf', body.token);
      set('_csrf_header', body.header || 'X-CSRF-TOKEN');
      set('_csrf_parameter', body.parameter || '_csrf');
    } catch (e) { console.debug('ensureCsrf failed', e); }
  }

  async function fetchJson(url, opts) {
    opts = opts || {};
    opts.credentials = opts.credentials || 'include';
    opts.headers = opts.headers || {};
    opts.headers['X-Requested-With'] = opts.headers['X-Requested-With'] || 'XMLHttpRequest';

    try {
      const method = (opts.method || 'GET').toUpperCase();
      if (method !== 'GET') {
        const metaHeader = document.querySelector('meta[name="_csrf_header"]');
        const metaToken = document.querySelector('meta[name="_csrf"]');
        const headerName = metaHeader && metaHeader.getAttribute('content') ? metaHeader.getAttribute('content') : null;
        const token = metaToken && metaToken.getAttribute('content') ? metaToken.getAttribute('content') : null;
        if (headerName && token) {
          if (!opts.headers[headerName]) opts.headers[headerName] = token;
          if (!opts.headers['X-CSRF-TOKEN']) opts.headers['X-CSRF-TOKEN'] = token;
        }
        if (opts.body && !Object.keys(opts.headers).some(h => h.toLowerCase() === 'content-type')) {
          opts.headers['Content-Type'] = 'application/json';
        }
      }
    } catch (e) { console.debug('fetchJson csrf attach failed', e); }

    const res = await fetch(url, opts);
    if (!res.ok) {
      const text = await res.text().catch(() => '');
      throw new Error('HTTP ' + res.status + ' ' + text);
    }
    if (res.status === 204) return null;
    const ct = (res.headers && res.headers.get && res.headers.get('content-type')) || '';
    if (ct.toLowerCase().includes('json')) {
      try { return await res.json(); } catch (e) { return {}; }
    }
    const text = await res.text().catch(() => '');
    if (!text) return null;
    try { return JSON.parse(text); } catch (e) { /* not JSON */ }
    return text;
  }

  function escapeHtml(v) { return (v == null) ? '' : String(v).replace(/[&<>'"`]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":"&#39;","`":"&#96;"})[c]); }

  let requestChart = null;
  let requestChartResizeObserver = null;
  let requestChartLtpTimer = null;
  let requestChartLiveState = null;

  function requestValue(row, primary, fallback) {
    return row && row[primary] != null ? row[primary] : (fallback ? row[fallback] : null);
  }

  function requestChartDateRange(row) {
    const source = requestValue(row, 'createdAt') || requestValue(row, 'triggeredAt') || requestValue(row, 'entryAt');
    const day = source ? new Date(source) : new Date();
    if (Number.isNaN(day.getTime())) return {};
    const format = function (value) { return value.toISOString().slice(0, 10); };
    // A request can be configured on a weekend or market holiday.  One calendar
    // day back would then start on Saturday/Sunday and omit Friday altogether.
    // Keep a full week of completed sessions visible so the chart has candles
    // even when the request was created while markets were closed.
    const from = new Date(day); from.setDate(from.getDate() - 7);
    const to = new Date(day); to.setDate(to.getDate() + 1);
    return { from: format(from), to: format(to) };
  }

  function candleTime(candle) {
    const date = candle && candle.date;
    const time = candle && candle.time;
    if (!date) return null;
    const match = String(date).match(/^(\d{4})-(\d{2})-(\d{2})$/);
    const clock = String(time || '00:00').match(/^(\d{2}):(\d{2})(?::(\d{2}))?/);
    if (!match || !clock) return null;
    // Lightweight Charts renders intraday timestamps as UTC.  Use the IST wall
    // clock as UTC so a 09:15 NSE candle remains displayed as 09:15.
    return Math.floor(Date.UTC(Number(match[1]), Number(match[2]) - 1, Number(match[3]), Number(clock[1]), Number(clock[2]), Number(clock[3] || 0)) / 1000);
  }

  function finiteCandlePrice(value) {
    // Number(null) is zero.  Historical providers use null for a missing OHLC
    // value, and accepting it would render a misleading chart centred on zero.
    if (value == null || value === '') return null;
    const numeric = Number(value);
    return Number.isFinite(numeric) ? numeric : null;
  }

  function closeRequestChart() {
    const modal = document.getElementById('tradeChartModal');
    if (modal) modal.classList.remove('open');
    if (requestChartResizeObserver) { requestChartResizeObserver.disconnect(); requestChartResizeObserver = null; }
    if (requestChartLtpTimer) { clearInterval(requestChartLtpTimer); requestChartLtpTimer = null; }
    requestChartLiveState = null;
    if (requestChart) { requestChart.remove(); requestChart = null; }
    const canvas = document.getElementById('tradeChartCanvas');
    if (canvas) canvas.innerHTML = '';
  }

  function addRequestPriceLine(series, levels, label, value, color, source) {
    const price = Number(value);
    if (!Number.isFinite(price)) return;
    series.createPriceLine({ price: price, color: color, lineWidth: 2, lineStyle: 2, axisLabelVisible: true, title: label });
    levels.push('<span style="color:' + color + '">' + escapeHtml(label) + ': ' + escapeHtml(price) + (source ? ' (' + escapeHtml(source) + ')' : '') + '</span>');
  }

  function usableChartCandles(response) {
    return (response && response.candles ? response.candles : []).map(function (candle) {
      const time = candleTime(candle);
      const open = finiteCandlePrice(candle.open);
      const high = finiteCandlePrice(candle.high);
      const low = finiteCandlePrice(candle.low);
      const close = finiteCandlePrice(candle.close);
      // Some Sharekhan responses contain placeholder all-zero rows. They are not
      // market candles and would collapse the scale away from the live price.
      const allZero = open === 0 && high === 0 && low === 0 && close === 0;
      const invalidRange = high == null || low == null || open == null || close == null || high < Math.max(open, close, low) || low > Math.min(open, close, high);
      return time == null || allZero || invalidRange ? null : { time: time, open: open, high: high, low: low, close: close };
    }).filter(Boolean);
  }

  async function loadRequestChartCandles(scripCode, range) {
    const mstockQuery = new URLSearchParams({ scripCode: String(scripCode), interval: '5minute', from: range.from, to: range.to });
    try {
      const mstock = await fetchJson('/api/mstock/historical/candles?' + mstockQuery.toString());
      const candles = usableChartCandles(mstock);
      if (candles.length) return { response: mstock, candles: candles, source: 'MStock' };
    } catch (error) {
      console.debug('MStock candles unavailable; trying Sharekhan history.', error);
    }
    const sharekhanQuery = new URLSearchParams({ scripCode: String(scripCode), interval: '5minute', from: range.from, to: range.to });
    const sharekhan = await fetchJson('/api/sharekhan/historical/candles?' + sharekhanQuery.toString());
    return { response: sharekhan, candles: usableChartCandles(sharekhan), source: 'Sharekhan' };
  }

  async function loadRequestChartLtp(scripCode, forceRefresh) {
    const cached = resolveCachedLtpValue(null, scripCode);
    if (!forceRefresh && cached != null && Number.isFinite(cached)) return cached;
    try {
      const response = await fetchJson('/api/mstock/ltp/by-script?scripCode=' + encodeURIComponent(scripCode));
      const ltp = finiteCandlePrice(response && response.last_price);
      if (ltp != null) {
        ltpCache[String(scripCode)] = { last_price: ltp };
        return ltp;
      }
    } catch (error) {
      console.debug('Chart LTP lookup unavailable.', error);
    }
    return null;
  }

  async function openRequestChart(row, chartLabel) {
    const modal = document.getElementById('tradeChartModal');
    const title = document.getElementById('tradeChartTitle');
    const meta = document.getElementById('tradeChartMeta');
    const status = document.getElementById('tradeChartStatus');
    const canvas = document.getElementById('tradeChartCanvas');
    const levels = document.getElementById('tradeChartLevels');
    if (!modal || !title || !meta || !status || !canvas || !levels) return;
    closeRequestChart(); modal.classList.add('open');
    const symbol = requestValue(row, 'instrument') || requestValue(row, 'symbol') || requestValue(row, 'tradingSymbol') || 'Unknown symbol';
    const requestScripCode = requestValue(row, 'scripCode', 'scrip_code');
    const spotScripCode = requestValue(row, 'spotScripCode', 'spot_scrip_code');
    const allLevelsUseSpot = !!row.useSpotForEntry && !!row.useSpotForSl && !!row.useSpotForTarget;
    const scripCode = allLevelsUseSpot && spotScripCode ? spotScripCode : requestScripCode;
    const recordLabel = chartLabel || 'Trading Request';
    title.textContent = symbol + ' — ' + recordLabel + ' Chart';
    meta.textContent = '5-minute candles · ' + (allLevelsUseSpot ? 'Spot · ' : '') + (requestValue(row, 'exchange') || 'exchange unavailable') + (scripCode ? ' · Scrip ' + scripCode : '');
    levels.innerHTML = '';
    if (!scripCode) { status.textContent = 'This ' + recordLabel.toLowerCase() + ' has no scrip code, so historical candles cannot be resolved.'; return; }
    if (!window.LightweightCharts) { status.textContent = 'TradingView Lightweight Charts could not be loaded. Check network access and retry.'; return; }
    try {
      const range = requestChartDateRange(row);
      const loaded = await loadRequestChartCandles(scripCode, range);
      const response = loaded.response;
      const data = loaded.candles;
      if (!data.length) { status.textContent = 'Historical data was returned without usable OHLC prices for this ' + recordLabel.toLowerCase() + '.'; return; }
      canvas.innerHTML = '';
      requestChart = window.LightweightCharts.createChart(canvas, { autoSize: true, width: canvas.clientWidth || 900, height: 460, layout: { background: { color: '#ffffff' }, textColor: '#222' }, grid: { vertLines: { color: '#f0f2f5' }, horzLines: { color: '#f0f2f5' } }, rightPriceScale: { autoScale: true, alignLabels: true, scaleMargins: { top: 0.12, bottom: 0.12 } }, leftPriceScale: { visible: false }, timeScale: { timeVisible: true, secondsVisible: false } });
      const series = requestChart.addSeries(window.LightweightCharts.CandlestickSeries, { upColor: '#16a34a', downColor: '#dc2626', borderVisible: false, wickUpColor: '#16a34a', wickDownColor: '#dc2626', lastValueVisible: false, priceLineVisible: false, priceFormat: { type: 'price', precision: 2, minMove: 0.01 } });
      series.setData(data);
      const labels = [];
      const liveLtp = await loadRequestChartLtp(scripCode);
      let ltpLine = null;
      if (liveLtp != null) {
        ltpLine = series.createPriceLine({ price: liveLtp, color: '#7c3aed', lineWidth: 2, lineStyle: window.LightweightCharts.LineStyle.Dashed, axisLabelVisible: true, title: 'LTP' });
        labels.push('<span style="color:#7c3aed">LTP: ' + escapeHtml(liveLtp) + (allLevelsUseSpot ? ' (Spot)' : ' (Option)') + '</span>');
      }
      addRequestPriceLine(series, labels, 'Entry', requestValue(row, 'entryPrice', 'entry'), '#2563eb', row.useSpotForEntry ? 'Spot' : 'Option');
      addRequestPriceLine(series, labels, 'SL', requestValue(row, 'stopLoss', 'stop_loss'), '#dc2626', row.useSpotForSl ? 'Spot' : 'Option');
      addRequestPriceLine(series, labels, 'T1', requestValue(row, 'target1', 't1'), '#16a34a', row.useSpotForTarget ? 'Spot' : 'Option');
      addRequestPriceLine(series, labels, 'T2', requestValue(row, 'target2', 't2'), '#15803d', row.useSpotForTarget ? 'Spot' : 'Option');
      addRequestPriceLine(series, labels, 'T3', requestValue(row, 'target3', 't3'), '#166534', row.useSpotForTarget ? 'Spot' : 'Option');
      const status = String(requestValue(row, 'status') || '').toUpperCase();
      const exited = requestValue(row, 'exitedAt') || status === 'EXITED' || status.indexOf('EXITED_') === 0;
      if (exited) addRequestPriceLine(series, labels, 'Exit', requestValue(row, 'exitPrice', 'exit_price'), '#ea580c', 'Actual');
      levels.innerHTML = labels.join('');
      requestChart.timeScale().fitContent();
      requestChartLiveState = { chart: requestChart, series: series, ltpLine: ltpLine, scripCode: scripCode, allLevelsUseSpot: allLevelsUseSpot };
      requestChartLtpTimer = setInterval(async function () {
        const state = requestChartLiveState;
        if (!state || state.chart !== requestChart) return;
        const nextLtp = await loadRequestChartLtp(state.scripCode, true);
        if (nextLtp == null || !requestChartLiveState || requestChartLiveState !== state) return;
        if (state.ltpLine) state.ltpLine.applyOptions({ price: nextLtp });
        else state.ltpLine = state.series.createPriceLine({ price: nextLtp, color: '#7c3aed', lineWidth: 2, lineStyle: window.LightweightCharts.LineStyle.Dashed, axisLabelVisible: true, title: 'LTP' });
      }, 5000);
      status.textContent = data.length + ' candles · ' + (response.tradingSymbol || symbol) + ' · ' + loaded.source;
    } catch (error) {
      status.textContent = 'Could not load the chart: ' + (error && error.message ? error.message : error);
    }
  }

  function tradeScopeMeta(row) {
    const brokerName = row && row.brokerName ? String(row.brokerName) : '';
    const rawScope = row && row.tradeScope ? String(row.tradeScope).toUpperCase() : '';
    const simulator = !!(row && row.simulator) || rawScope === 'SIMULATOR' || brokerName.toLowerCase() === 'simulator';
    return {
      label: simulator ? 'Simulator' : 'Own',
      className: simulator ? 'trade-scope-simulator' : 'trade-scope-own',
      title: brokerName ? ('Broker: ' + brokerName) : ''
    };
  }

  function tradeScopeCellHtml(row) {
    const meta = tradeScopeMeta(row || {});
    return '<td><span class="trade-scope-badge ' + meta.className + '"' +
           (meta.title ? ' title="' + escapeHtml(meta.title) + '"' : '') +
           '>' + escapeHtml(meta.label) + '</span></td>';
  }

  function booleanLabel(value) {
    return value === true || String(value).toLowerCase() === 'true' ? 'Yes' : 'No';
  }

  function currentTradeScope() {
    return window.currentUserTab === 'simulator' ? 'simulator' : 'own';
  }

  function currentAnalyticsScope() {
    if (window.currentUserTab === 'simulator') return 'simulator';
    return 'own';
  }

  function activeAnalyticsScope(scope) {
    if (scope) return scope;
    const panel = document.getElementById('analyticsPanel');
    if (window.currentUserTab === 'simulator' || (panel && panel.dataset.scope === 'simulator')) return 'simulator';
    return currentAnalyticsScope();
  }

  function updatePnlStyle(element, value) {
    if (!element) return;
    const num = Number(value);
    if (!isNaN(num)) {
      element.style.color = num >= 0 ? 'green' : 'red';
      element.style.fontWeight = 'bold';
    } else {
      element.style.color = '';
      element.style.fontWeight = 'normal';
    }
  }

  function marketDateIso() {
    try {
      const parts = new Intl.DateTimeFormat('en-CA', {
        timeZone: 'Asia/Kolkata',
        year: 'numeric',
        month: '2-digit',
        day: '2-digit'
      }).formatToParts(new Date());
      const get = function(type) {
        const p = parts.find(function(x) { return x.type === type; });
        return p ? p.value : '';
      };
      return get('year') + '-' + get('month') + '-' + get('day');
    } catch (e) { console.debug('marketDateIso failed', e); }
    return new Date().toISOString().slice(0, 10);
  }

  function formatSignedNumber(value) {
    if (value == null || Number.isNaN(Number(value))) return '-';
    return Number(value).toFixed(2);
  }

  function setSignedSummaryValue(el, value) {
    if (!el) return;
    const n = Number(value);
    if (value == null || Number.isNaN(n)) {
      el.innerText = '-';
      el.style.color = '';
      return;
    }
    el.innerText = formatSignedNumber(n);
    el.style.color = n > 0 ? 'green' : (n < 0 ? 'red' : '');
  }

  function updateDayPnlSummaryUi() {
    const runningTargets = [
      document.getElementById('todayRunningPnl'),
      document.getElementById('analyticsTodayRunningPnl')
    ];
    const bookedTargets = [
      document.getElementById('todayBookedPnl'),
      document.getElementById('analyticsTodayBookedPnl')
    ];
    const noteTargets = [
      document.getElementById('todayPnlSummaryNote'),
      document.getElementById('analyticsTodayPnlSummaryNote')
    ];
    const openTrades = Array.isArray(dayPnlSummaryState.openTrades) ? dayPnlSummaryState.openTrades : [];
    const totalOpen = openTrades.length;
    let priced = 0;
    for (const t of openTrades) {
      if(t.runningPnl!=null && Number.isFinite(Number(t.runningPnl))) {
        priced++;continue;
      }
      const key = deriveTradeLtpKey(t);
      const sc = t && (t.scripCode || t.scrip_code || t.scrip || t.tradingScripCode);
      const ltp = resolveCachedLtpValue(key, sc);
      if (ltp != null && !Number.isNaN(Number(ltp))) priced += 1;
    }
    const datePart = dayPnlSummaryState.marketDate || marketDateIso();
    const noteText = 'Across all broker accounts. Uses today\'s trades, independent of status filter. Open: ' + totalOpen + ', priced: ' + priced + ' (' + datePart + ')';
    runningTargets.forEach(function(el) { setSignedSummaryValue(el, dayPnlSummaryState.runningPnl); });
    bookedTargets.forEach(function(el) { setSignedSummaryValue(el, dayPnlSummaryState.bookedPnl); });
    ['todayEffectivePnl', 'analyticsTodayEffectivePnl'].forEach(function(id) { setSignedSummaryValue(document.getElementById(id), dayPnlSummaryState.effectivePnl); });
    ['todayTradingCosts', 'analyticsTodayTradingCosts'].forEach(function(id) { const el=document.getElementById(id); if(el) el.innerText=dayPnlSummaryState.tradingCosts == null ? '-' : formatAnalyticsNumber(dayPnlSummaryState.tradingCosts); });
    noteTargets.forEach(function(el) { if (el) el.innerText = noteText; });
  }

  function tradeDateIsoForSummary(trade) {
    if (!trade || typeof trade !== 'object') return null;
    const stamp = trade.triggeredAt || trade.entryAt || trade.exitedAt || null;
    if (typeof stamp === 'string' && stamp.length >= 10) return stamp.slice(0, 10);
    return null;
  }

  function deriveTradeLtpKey(row) {
    if (!row || typeof row !== 'object') return null;
    const symbol = row.instrument || row.symbol || row.tradingSymbol || null;
    const exchange = (row.exchange == null || row.exchange === '' || row.exchange === 'null') ? null : row.exchange;
    if (!symbol || !exchange) return symbol ? ('NSE:' + symbol) : null;
    const strike = row.strikePrice != null ? row.strikePrice : (row.strike || '');
    const optType = row.optionType || row.option_type || '';
    const expiry = row.expiry || '';
    const ex = String(exchange).toUpperCase();
    const underlyingMap = { NF: 'NSE', BF: 'BSE', NC: 'NSE', BC: 'BSE' };
    const optionMap = { NF: 'NFO', BF: 'BFO' };
    if (strike && strike !== '') {
      const mapped = (optionMap[ex] || ex);
      return mapped + ':' + symbol + expiry + strike + optType;
    }
    return (underlyingMap[ex] || ex) + ':' + symbol;
  }

  function recomputeRunningPnlSummary() {
    const openTrades = Array.isArray(dayPnlSummaryState.openTrades) ? dayPnlSummaryState.openTrades : [];
    let running = 0.0;
    let counted = 0;
    for (const t of openTrades) {
      if(t.runningPnl!=null && Number.isFinite(Number(t.runningPnl))) {
        running+=Number(t.runningPnl);counted++;continue;
      }
      const entry = Number(t && (t.actualEntryPrice != null ? t.actualEntryPrice : (t.entryPrice != null ? t.entryPrice : t.entry)));
      const qty = Number(t && t.quantity);
      if (Number.isNaN(entry) || Number.isNaN(qty)) continue;
      const key = deriveTradeLtpKey(t);
      const sc = t && (t.scripCode || t.scrip_code || t.scrip || t.tradingScripCode);
      const ltp = resolveCachedLtpValue(key, sc);
      if (ltp == null || Number.isNaN(Number(ltp))) continue;
      running += qty * (Number(ltp) - entry);
      counted += 1;
    }
    dayPnlSummaryState.runningPnl = counted > 0 ? running : null;
    updateDayPnlSummaryUi();
  }

  async function fetchOpenTradesForDay(userId, scope, marketDate) {
    const statuses = ['EXECUTED', 'EXIT_ORDER_PLACED', 'TARGET_ORDER_PLACED'];
    const all = [];
    let page = 0;
    const size = 100;
    for (let i = 0; i < 10; i++) {
      let url = '/api/orders/executed?userId=' + encodeURIComponent(userId) +
        '&scope=' + encodeURIComponent(scope || currentTradeScope()) +
        '&page=' + page + '&size=' + size;
      statuses.forEach(function(s) { url += '&status=' + encodeURIComponent(s); });
      const res = await fetchJson(url);
      const content = res && Array.isArray(res.content) ? res.content : (Array.isArray(res) ? res : []);
      if (!content.length) break;
      content.forEach(function(t) {
        if (tradeDateIsoForSummary(t) === marketDate) all.push(t);
      });
      if (res && res.last === true) break;
      const totalPages = Number(res && res.totalPages);
      if (!Number.isNaN(totalPages) && totalPages > 0 && page >= (totalPages - 1)) break;
      page += 1;
    }
    return all;
  }

  async function refreshDayPnlSummary(userId, scope, forceReload) {
    const hasAnySummaryTarget = document.getElementById('todayRunningPnl') || document.getElementById('analyticsTodayRunningPnl');
    if (!hasAnySummaryTarget) return;
    const uid = userId || window.selectedUserId;
    if (!uid) {
      dayPnlSummaryState = { userId: null, scope: null, marketDate: null, openTrades: [], bookedPnl: null, runningPnl: null };
      updateDayPnlSummaryUi();
      return;
    }
    const currentScope = scope || currentTradeScope();
    const mDate = marketDateIso();
    const seq = ++pnlSummaryLoadSeq;
    if (!forceReload && dayPnlSummaryState.userId === uid && dayPnlSummaryState.scope === currentScope && dayPnlSummaryState.marketDate === mDate) {
      recomputeRunningPnlSummary();
      return;
    }

    dayPnlSummaryState = { userId: uid, scope: currentScope, marketDate: mDate, openTrades: [], bookedPnl: null, runningPnl: null };
    updateDayPnlSummaryUi();

    try {
      const params = new URLSearchParams();
      params.set('userId', uid);
      params.set('scope', currentScope);
      params.set('from', mDate);
      params.set('to', mDate);

      const result = await Promise.allSettled([
        fetchJson('/api/analytics/trades?' + params.toString()),
        fetchOpenTradesForDay(uid, currentScope, mDate)
      ]);
      if (seq !== pnlSummaryLoadSeq) return;
      const analytics = result[0].status === 'fulfilled' ? result[0].value : null;
      const openTrades = result[1].status === 'fulfilled' ? result[1].value : [];
      dayPnlSummaryState.bookedPnl = analytics && analytics.summary ? analytics.summary.realizedPnl : null;
      dayPnlSummaryState.effectivePnl = analytics && analytics.summary ? analytics.summary.effectiveRealizedPnl : null;
      dayPnlSummaryState.tradingCosts = analytics && analytics.summary ? analytics.summary.totalTradeCost : null;
      dayPnlSummaryState.openTrades = Array.isArray(openTrades) ? openTrades : [];
      recomputeRunningPnlSummary();
    } catch (e) {
      console.error('Failed to refresh day pnl summary', e);
    }
  }

  function formatAnalyticsNumber(value, decimals) {
    if (value == null || value === '' || isNaN(Number(value))) return '-';
    return Number(value).toFixed(decimals == null ? 2 : decimals);
  }

  function formatAnalyticsPercent(value) {
    if (value == null || isNaN(Number(value))) return '-';
    return Number(value).toFixed(1) + '%';
  }

  function formatAnalyticsDateTime(value) {
    if (!value) return '-';
    return String(value).replace('T', ' ').replace(/\.\d+$/, '');
  }

  function analyticsValueClass(value) {
    const num = Number(value);
    if (isNaN(num) || num === 0) return '';
    return num > 0 ? ' positive' : ' negative';
  }


  function formatAnalyticsAxisValue(value) {
    const num = Number(value);
    if (!isFinite(num)) return '0';
    const absolute = Math.abs(num);
    if (absolute >= 10000000) return (num / 10000000).toFixed(1).replace(/\.0$/, '') + 'Cr';
    if (absolute >= 100000) return (num / 100000).toFixed(1).replace(/\.0$/, '') + 'L';
    if (absolute >= 1000) return (num / 1000).toFixed(1).replace(/\.0$/, '') + 'K';
    return num.toFixed(0);
  }

  function renderEquityChart(byDay) {
    const chart = document.getElementById('analyticsEquityChart');
    if (!chart) return;
    if (!Array.isArray(byDay) || !byDay.length) {
      chart.innerHTML = '<div class="analytics-equity-empty">No daily profit data for this range.</div>';
      return;
    }

    let runningPnl = 0;
    const points = byDay.map(function(row) {
      const dailyPnl = Number(row.realizedPnl);
      runningPnl += isFinite(dailyPnl) ? dailyPnl : 0;
      const suppliedCumulative = row.cumulativeRealizedPnl == null ? NaN : Number(row.cumulativeRealizedPnl);
      return {
        date: String(row.date || ''),
        dailyPnl: isFinite(dailyPnl) ? dailyPnl : 0,
        cumulativePnl: isFinite(suppliedCumulative) ? suppliedCumulative : runningPnl
      };
    });

    const width = 900;
    const height = 300;
    const margin = { top: 18, right: 20, bottom: 46, left: 64 };
    const plotWidth = width - margin.left - margin.right;
    const plotHeight = height - margin.top - margin.bottom;
    const allValues = [0];
    points.forEach(function(point) {
      allValues.push(point.dailyPnl, point.cumulativePnl);
    });
    let minValue = Math.min.apply(null, allValues);
    let maxValue = Math.max.apply(null, allValues);
    if (minValue === maxValue) {
      const padding = Math.max(Math.abs(minValue) * 0.1, 1);
      minValue -= padding;
      maxValue += padding;
    } else {
      const padding = (maxValue - minValue) * 0.08;
      minValue -= padding;
      maxValue += padding;
    }

    const xAt = function(index) {
      return points.length === 1 ? margin.left + plotWidth / 2 : margin.left + (index * plotWidth / (points.length - 1));
    };
    const yAt = function(value) {
      return margin.top + ((maxValue - value) / (maxValue - minValue)) * plotHeight;
    };
    const zeroY = yAt(0);
    const gridLines = [];
    for (let i = 0; i <= 4; i += 1) {
      const value = maxValue - ((maxValue - minValue) * i / 4);
      const y = margin.top + (plotHeight * i / 4);
      gridLines.push('<line x1="' + margin.left + '" y1="' + y.toFixed(2) + '" x2="' + (width - margin.right) + '" y2="' + y.toFixed(2) + '" stroke="#e7ebf2" stroke-width="1"/>');
      gridLines.push('<text x="' + (margin.left - 9) + '" y="' + (y + 4).toFixed(2) + '" text-anchor="end" fill="#687386" font-size="11">' + escapeHtml(formatAnalyticsAxisValue(value)) + '</text>');
    }

    const slotWidth = plotWidth / Math.max(points.length, 1);
    const barWidth = Math.max(3, Math.min(18, slotWidth * 0.52));
    const bars = points.map(function(point, index) {
      const x = xAt(index) - barWidth / 2;
      const valueY = yAt(point.dailyPnl);
      const y = Math.min(valueY, zeroY);
      const barHeight = Math.max(1, Math.abs(zeroY - valueY));
      const color = point.dailyPnl >= 0 ? '#58a67d' : '#dc6b6b';
      return '<rect x="' + x.toFixed(2) + '" y="' + y.toFixed(2) + '" width="' + barWidth.toFixed(2) + '" height="' + barHeight.toFixed(2) + '" rx="2" fill="' + color + '" opacity="0.5"><title>' + escapeHtml(point.date + ' | Daily PnL: ' + formatAnalyticsNumber(point.dailyPnl) + ' | Equity: ' + formatAnalyticsNumber(point.cumulativePnl)) + '</title></rect>';
    }).join('');

    const linePoints = points.map(function(point, index) {
      return xAt(index).toFixed(2) + ',' + yAt(point.cumulativePnl).toFixed(2);
    }).join(' ');
    const firstX = xAt(0).toFixed(2);
    const lastX = xAt(points.length - 1).toFixed(2);
    const areaPoints = firstX + ',' + zeroY.toFixed(2) + ' ' + linePoints + ' ' + lastX + ',' + zeroY.toFixed(2);
    const dots = points.map(function(point, index) {
      const color = point.dailyPnl >= 0 ? '#16804b' : '#c53939';
      return '<circle cx="' + xAt(index).toFixed(2) + '" cy="' + yAt(point.cumulativePnl).toFixed(2) + '" r="3.5" fill="' + color + '" stroke="#fff" stroke-width="1.5"><title>' + escapeHtml(point.date + ' | Daily PnL: ' + formatAnalyticsNumber(point.dailyPnl) + ' | Equity: ' + formatAnalyticsNumber(point.cumulativePnl)) + '</title></circle>';
    }).join('');

    const maxLabels = 7;
    const labelEvery = Math.max(1, Math.ceil(points.length / maxLabels));
    const dateLabels = points.map(function(point, index) {
      if (index % labelEvery !== 0 && index !== points.length - 1) return '';
      const shortDate = point.date.length >= 10 ? point.date.slice(5) : point.date;
      return '<text x="' + xAt(index).toFixed(2) + '" y="' + (height - 18) + '" text-anchor="middle" fill="#687386" font-size="11">' + escapeHtml(shortDate) + '</text>';
    }).join('');

    chart.innerHTML = '<svg viewBox="0 0 ' + width + ' ' + height + '" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">' +
      '<defs><linearGradient id="analyticsEquityFill" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#2b7cff" stop-opacity="0.24"/><stop offset="100%" stop-color="#2b7cff" stop-opacity="0.02"/></linearGradient></defs>' +
      gridLines.join('') +
      '<line x1="' + margin.left + '" y1="' + zeroY.toFixed(2) + '" x2="' + (width - margin.right) + '" y2="' + zeroY.toFixed(2) + '" stroke="#9da7b5" stroke-width="1"/>' +
      bars +
      '<polygon points="' + areaPoints + '" fill="url(#analyticsEquityFill)"/>' +
      '<polyline points="' + linePoints + '" fill="none" stroke="#2b7cff" stroke-width="3" stroke-linejoin="round" stroke-linecap="round"/>' +
      dots + dateLabels +
      '<text x="15" y="' + (margin.top + plotHeight / 2) + '" transform="rotate(-90 15 ' + (margin.top + plotHeight / 2) + ')" text-anchor="middle" fill="#687386" font-size="11">Realized PnL</text>' +
      '</svg>';
  }

  function setDefaultAnalyticsDates() {
    const fromEl = document.getElementById('analyticsFrom');
    const toEl = document.getElementById('analyticsTo');
    if (!fromEl || !toEl || (fromEl.value && toEl.value)) return;
    const to = new Date();
    const from = new Date();
    from.setDate(to.getDate() - 30);
    const asDateInput = d => {
      const year = d.getFullYear();
      const month = String(d.getMonth() + 1).padStart(2, '0');
      const day = String(d.getDate()).padStart(2, '0');
      return year + '-' + month + '-' + day;
    };
    if (!toEl.value) toEl.value = asDateInput(to);
    if (!fromEl.value) fromEl.value = asDateInput(from);
  }

  function renderAnalyticsEmpty(message) {
    const state = document.getElementById('analyticsState');
    const cards = document.getElementById('analyticsCards');
    const symbolBody = document.querySelector('#analyticsSymbolTable tbody');
    const dayBody = document.querySelector('#analyticsDayTable tbody');
    const narrativeBox = document.getElementById('analyticsAiNarrativeBox');
    const narrative = document.getElementById('analyticsAiNarrative');
    if (state) state.innerText = message || '';
    if (cards) cards.innerHTML = '';
    renderEquityChart([]);
    if (symbolBody) symbolBody.innerHTML = '<tr><td colspan="5">No symbol data</td></tr>';
    if (dayBody) dayBody.innerHTML = '<tr><td colspan="4">No daily data</td></tr>';
    if (narrativeBox) narrativeBox.style.display = 'none';
    if (narrative) narrative.innerText = '';
  }

  function renderAnalytics(data) {
    const state = document.getElementById('analyticsState');
    const cards = document.getElementById('analyticsCards');
    const symbolBody = document.querySelector('#analyticsSymbolTable tbody');
    const dayBody = document.querySelector('#analyticsDayTable tbody');
    const narrativeBox = document.getElementById('analyticsAiNarrativeBox');
    const narrative = document.getElementById('analyticsAiNarrative');
    if (!cards || !symbolBody || !dayBody) return;
    const summary = data && data.summary ? data.summary : {};
    if (state) {
      const filters = data && data.filters ? data.filters : {};
      state.innerText = filters.from && filters.to ? ('Range: ' + filters.from + ' to ' + filters.to) : '';
    }

    const cardDefs = [
      ['Gross Realized PnL', formatAnalyticsNumber(summary.realizedPnl), summary.realizedPnl],
      ['Brokerage', formatAnalyticsNumber(summary.brokerage), null],
      ['Government Taxes & Charges', formatAnalyticsNumber(summary.governmentTaxes), null],
      ['Est. Total Trade Cost', formatAnalyticsNumber(summary.totalTradeCost), null],
      ['Est. Effective Realized PnL', formatAnalyticsNumber(summary.effectiveRealizedPnl), summary.effectiveRealizedPnl],
      ['Win Rate', formatAnalyticsPercent(summary.winRate), null],
      ['Profit Factor', formatAnalyticsNumber(summary.profitFactor), null],
      ['Closed Trades', String(summary.totalClosedTrades != null ? summary.totalClosedTrades : 0), null],
      ['Average Win', formatAnalyticsNumber(summary.averageWin), summary.averageWin],
      ['Average Loss', formatAnalyticsNumber(summary.averageLoss), summary.averageLoss],
      ['Best/Worst', formatAnalyticsNumber(summary.bestTradePnl) + ' / ' + formatAnalyticsNumber(summary.worstTradePnl), null],
      ['Max Funds In Use', formatAnalyticsNumber(summary.maxFundUseAtTime) + (summary.activeTradesAtMaxFundUse != null ? ' / Trades ' + summary.activeTradesAtMaxFundUse : '') + (summary.maxFundUseAt ? ' at ' + String(summary.maxFundUseAt).replace('T', ' ') : ''), null],
      ['Open Trades', String(summary.openTrades != null ? summary.openTrades : 0) + ' / Qty ' + String(summary.openQuantity != null ? summary.openQuantity : 0), null]
    ];
    cards.innerHTML = cardDefs.map(def =>
      '<div class="analytics-card"><div class="label">' + escapeHtml(def[0]) + '</div><div class="value' + analyticsValueClass(def[2]) + '">' + escapeHtml(def[1]) + '</div></div>'
    ).join('');


    const bySymbol = Array.isArray(data && data.bySymbol) ? data.bySymbol : [];
    symbolBody.innerHTML = bySymbol.length ? bySymbol.map(row =>
      '<tr><td>' + escapeHtml(row.symbol || '-') + '</td>' +
      '<td>' + escapeHtml(String(row.closedCount || 0)) + '</td>' +
      '<td style="color:' + (Number(row.realizedPnl || 0) >= 0 ? 'green' : 'red') + ';font-weight:bold">' + escapeHtml(formatAnalyticsNumber(row.realizedPnl)) + '</td>' +
      '<td>' + escapeHtml(formatAnalyticsPercent(row.winRate)) + '</td>' +
      '<td>' + escapeHtml(formatAnalyticsNumber(row.averagePnl)) + '</td></tr>'
    ).join('') : '<tr><td colspan="5">No symbol data</td></tr>';

    const byDay = Array.isArray(data && data.byDay) ? data.byDay : [];
    renderEquityChart(byDay);
    dayBody.innerHTML = byDay.length ? byDay.map(row =>
      '<tr><td>' + escapeHtml(row.date || '-') + '</td>' +
      '<td>' + escapeHtml(String(row.closedCount || 0)) + '</td>' +
      '<td style="color:' + (Number(row.realizedPnl || 0) >= 0 ? 'green' : 'red') + ';font-weight:bold">' + escapeHtml(formatAnalyticsNumber(row.realizedPnl)) + '</td>' +
      '<td>' + escapeHtml(formatAnalyticsNumber(row.cumulativeRealizedPnl)) + '</td></tr>'
    ).join('') : '<tr><td colspan="4">No daily data</td></tr>';

    if (narrativeBox && narrative) {
      if (data && data.aiNarrative) {
        narrativeBox.style.display = 'block';
        narrative.innerText = data.aiNarrative;
      } else {
        narrativeBox.style.display = 'none';
        narrative.innerText = '';
      }
    }
  }

  function selectedAnalyticsSources() {
    const select = document.getElementById('analyticsSource');
    if (!select) return [];
    return Array.from(select.selectedOptions || []).map(function(option) {
      return (option.value || '').trim();
    }).filter(Boolean);
  }

  function syncAnalyticsSourceAllOption() {
    const select = document.getElementById('analyticsSource');
    if (!select || !select.options.length) return;
    const selectedSources = selectedAnalyticsSources();
    select.options[0].selected = selectedSources.length === 0;
  }

  async function loadAnalyticsSourcesForUser(userId, scope) {
    const select = document.getElementById('analyticsSource');
    if (!select) return;
    const uid = userId || window.selectedUserId;
    const analyticsScope = activeAnalyticsScope(scope);
    if (!uid) {
      select.innerHTML = '<option value="">All</option>';
      delete select.dataset.sourceKey;
      return;
    }
    const key = String(uid) + '|' + String(analyticsScope || '');
    if (select.dataset.sourceKey === key) return;
    const previousSources = selectedAnalyticsSources();
    try {
      const params = new URLSearchParams();
      params.set('userId', uid);
      if (analyticsScope) params.set('scope', analyticsScope);
      const sources = await fetchJson('/api/analytics/sources?' + params.toString());
      const sourceList = Array.isArray(sources) ? sources.filter(function(source) {
        return source != null && String(source).trim();
      }).map(function(source) { return String(source).trim(); }) : [];
      select.innerHTML = '<option value="">All</option>' + sourceList.map(function(source) {
        return '<option value="' + escapeHtml(source) + '">' + escapeHtml(source) + '</option>';
      }).join('');
      const preserved = previousSources.filter(function(source) { return sourceList.includes(source); });
      Array.from(select.options).forEach(function(option) {
        option.selected = option.value ? preserved.includes(option.value) : preserved.length === 0;
      });
      select.dataset.sourceKey = key;
    } catch (e) {
      console.error('Failed to load analytics sources', e);
      if (!select.options.length) select.innerHTML = '<option value="">All</option>';
    }
  }

  async function loadExecutionSourcesForUser(userId, scope) {
    const select = document.getElementById('executionSourceFilter');
    if (!select) return;
    const uid = userId || window.selectedUserId;
    const tradeScope = scope || currentTradeScope();
    if (!uid) {
      select.innerHTML = '<option value="">All sources</option>';
      delete select.dataset.sourceKey;
      return;
    }
    const key = String(uid) + '|' + String(tradeScope || '');
    if (select.dataset.sourceKey === key) return;
    const loadSeq = ++executionSourcesLoadSeq;
    const previous = select.value;
    try {
      const params = new URLSearchParams();
      params.set('userId', uid);
      if (tradeScope) params.set('scope', tradeScope);
      const sources = await fetchJson('/api/analytics/sources?' + params.toString());
      if (loadSeq !== executionSourcesLoadSeq) return;
      const sourceList = Array.isArray(sources) ? sources.filter(function(source) {
        return source != null && String(source).trim();
      }).map(function(source) { return String(source).trim(); }) : [];
      select.innerHTML = '<option value="">All sources</option>' + sourceList.map(function(source) {
        return '<option value="' + escapeHtml(source) + '">' + escapeHtml(source) + '</option>';
      }).join('');
      if (previous && sourceList.includes(previous)) select.value = previous;
      select.dataset.sourceKey = key;
    } catch (e) {
      if (loadSeq !== executionSourcesLoadSeq) return;
      console.error('Failed to load execution sources', e);
    }
  }

  let analyticsBrokerUserId = null;
  async function loadAnalyticsBrokers(uid) {
    const select=document.getElementById('analyticsBroker');
    if (!select || String(analyticsBrokerUserId)===String(uid)) return;
    const rows=await fetchJson(brokerListUrl(uid));
    select.replaceChildren(new Option('All accounts',''));
    rows.forEach(function(b) { select.append(new Option(b.brokerName + ' · Account ' + b.id, b.id)); });
    analyticsBrokerUserId=uid;
  }

  async function loadAnalyticsForUser(userId, useGemini, scope) {
    const uid = userId || window.selectedUserId;
    if (!uid) { renderAnalyticsEmpty('No user selected'); return; }
    setDefaultAnalyticsDates();
    const analyticsScope = activeAnalyticsScope(scope);
    const state = document.getElementById('analyticsState');
    const refreshBtn = document.getElementById('analyticsRefreshBtn');
    const geminiBtn = document.getElementById('analyticsGeminiBtn');
    if (state) state.innerText = useGemini ? 'Asking Gemini to analyze analytics...' : 'Loading analytics...';
    try {
      if (refreshBtn) refreshBtn.disabled = true;
      if (geminiBtn) geminiBtn.disabled = true;
      await loadAnalyticsBrokers(uid);
      await loadAnalyticsSourcesForUser(uid, analyticsScope);
      const params = analyticsQueryParams(uid, analyticsScope);
      if (useGemini) params.set('ai', 'true');
      const data = await fetchJson('/api/analytics/trades?' + params.toString());
      renderAnalytics(data);
      refreshDayPnlSummary(uid, analyticsScope, false).catch(function(){});
    } catch (e) {
      console.error('Failed to load analytics', e);
      renderAnalyticsEmpty('Error loading analytics');
    } finally {
      if (refreshBtn) refreshBtn.disabled = false;
      if (geminiBtn) geminiBtn.disabled = false;
    }
  }

  function analyticsQueryParams(uid, analyticsScope) {
    const params = new URLSearchParams();
    params.set('userId', uid);
    params.set('scope', analyticsScope);
    const broker=(document.getElementById('analyticsBroker') || {}).value;
    if (broker) params.set('brokerCredentialsId', broker);
    const from = (document.getElementById('analyticsFrom') || {}).value;
    const to = (document.getElementById('analyticsTo') || {}).value;
    const symbol = ((document.getElementById('analyticsSymbol') || {}).value || '').trim();
    const sources = selectedAnalyticsSources();
    const intraday = !!((document.getElementById('analyticsIntraday') || {}).checked);
    if (from) params.set('from', from);
    if (to) params.set('to', to);
    if (symbol) params.set('symbol', symbol);
    sources.forEach(function(source) { params.append('source', source); });
    if (intraday) params.set('intraday', 'true');
    return params;
  }

  async function downloadAnalyticsPdf() {
    const uid = window.selectedUserId;
    if (!uid) return;
    setDefaultAnalyticsDates();
    const button = document.getElementById('analyticsPdfBtn');
    const state = document.getElementById('analyticsState');
    try {
      if (button) button.disabled = true;
      if (state) state.innerText = 'Generating PDF report...';
      const params = analyticsQueryParams(uid, activeAnalyticsScope());
      const response = await fetch('/api/analytics/trades/report.pdf?' + params.toString(), { credentials: 'same-origin' });
      if (!response.ok || !(response.headers.get('Content-Type') || '').includes('application/pdf')) {
        throw new Error('PDF download failed. Refresh your session and try again.');
      }
      const blob = await response.blob();
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      const disposition = response.headers.get('Content-Disposition') || '';
      const filename = /filename="?([^";]+)"?/.exec(disposition);
      link.href = url;
      link.download = filename ? filename[1] : 'trade-analytics.pdf';
      document.body.appendChild(link);
      link.click();
      link.remove();
      setTimeout(function() { URL.revokeObjectURL(url); }, 60000);
      if (state) state.innerText = 'PDF report downloaded.';
    } catch (error) {
      if (state) state.innerText = error.message || 'Unable to download PDF report.';
    } finally {
      if (button) button.disabled = false;
    }
  }

  function refreshAnalyticsForSelectedUser() {
    if (window.selectedUserId) loadAnalyticsForUser(window.selectedUserId, false, activeAnalyticsScope()).catch(function(){});
  }

  function wireAnalytics() {
    setDefaultAnalyticsDates();
    const pdfBtn = document.getElementById('analyticsPdfBtn');
    if (pdfBtn) pdfBtn.addEventListener('click', downloadAnalyticsPdf);
    const btn = document.getElementById('analyticsRefreshBtn');
    if (btn) btn.addEventListener('click', refreshAnalyticsForSelectedUser);
    const geminiBtn = document.getElementById('analyticsGeminiBtn');
    if (geminiBtn) geminiBtn.addEventListener('click', function() {
      if (window.selectedUserId) loadAnalyticsForUser(window.selectedUserId, true, activeAnalyticsScope()).catch(function(){});
    });
    ['analyticsFrom', 'analyticsTo', 'analyticsIntraday', 'analyticsBroker'].forEach(function(id) {
      const el = document.getElementById(id);
      if (el) el.addEventListener('change', refreshAnalyticsForSelectedUser);
    });
    const source = document.getElementById('analyticsSource');
    if (source) source.addEventListener('change', function() {
      syncAnalyticsSourceAllOption();
      refreshAnalyticsForSelectedUser();
    });
    const symbol = document.getElementById('analyticsSymbol');
    if (symbol) {
      let timer = null;
      symbol.addEventListener('input', function() {
        clearTimeout(timer);
        timer = setTimeout(refreshAnalyticsForSelectedUser, 250);
      });
    }
    renderAnalyticsEmpty('Select a user');
  }

  function promptManualCloseOrderStatus(tradeId, hasPrice) {
    if (!hasPrice) return 'EXIT_ORDER_PLACED';
    const choice = prompt(
      'Close trade ' + tradeId + ' as:\n' +
      '1 = TARGET_ORDER_PLACED (wait for entered price)\n' +
      '2 = EXIT_ORDER_PLACED (chase the order)\n\n' +
      'Enter 1 or 2:',
      '2'
    );
    if (choice === null) return null;
    const normalized = String(choice).trim().toUpperCase();
    if (normalized === '1' || normalized === 'TARGET' || normalized === 'TARGET_ORDER_PLACED') {
      return 'TARGET_ORDER_PLACED';
    }
    if (normalized === '' || normalized === '2' || normalized === 'EXIT' || normalized === 'EXIT_ORDER_PLACED') {
      return 'EXIT_ORDER_PLACED';
    }
    alert('Please enter 1 for TARGET_ORDER_PLACED or 2 for EXIT_ORDER_PLACED.');
    return null;
  }

  // --- Instruments / option helpers ---
  async function fetchInstrumentsForExchange(exchange) {
    if (!exchange) return [];
    const tried = [];
    const url1 = '/api/scripts/instruments/' + encodeURIComponent(exchange);
    tried.push(url1);
    try {
      const j = await fetchJson(url1).catch(() => null);
      if (Array.isArray(j)) return j;
      if (j && Array.isArray(j.instruments)) return j.instruments;
    } catch (e) { console.debug('fetchInstruments json attempt1 failed', e); }

    const url2 = '/api/scripts/instruments?exchange=' + encodeURIComponent(exchange);
    tried.push(url2);
    try {
      const j2 = await fetchJson(url2).catch(() => null);
      if (Array.isArray(j2)) return j2;
      if (j2 && Array.isArray(j2.instruments)) return j2.instruments;
    } catch (e) { console.debug('fetchInstruments json attempt2 failed', e); }

    return [];
  }

  function populateInstruments(instruments) {
    const sel = document.getElementById('instrument'); if (!sel) return;
    const prevSearch = document.getElementById('admin-instrument-search'); if (prevSearch && Array.isArray(instruments) && instruments.length <= 500) prevSearch.remove();
    sel.innerHTML = '<option value="">Select Instrument</option>';
    if (!Array.isArray(instruments) || instruments.length === 0) { sel.disabled = true; return; }
    sel.disabled = false;
    const THRESH = 500, LIMIT = 300;
    const parent = sel.parentNode;
    let search = document.getElementById('admin-instrument-search');
    if (instruments.length > THRESH) {
      if (!search && parent) {
        search = document.createElement('input'); search.id = 'admin-instrument-search'; search.type = 'search'; search.placeholder = 'Filter instruments...'; search.style.width = '100%'; search.style.marginBottom = '6px'; parent.insertBefore(search, sel);
        let timer = null; search.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(() => { const q = (search.value||'').trim().toUpperCase(); const matched = q ? instruments.filter(s => s.toUpperCase().includes(q)) : instruments.slice(0, LIMIT); sel.innerHTML = '<option value="">Select Instrument</option>' + matched.slice(0, LIMIT).map(s => '<option value="' + escapeHtml(s) + '">' + escapeHtml(s) + '</option>').join(''); }, 120); });
      }
      sel.innerHTML += instruments.slice(0, LIMIT).map(s => '<option value="' + escapeHtml(s) + '">' + escapeHtml(s) + '</option>').join('');
    } else {
      if (search) search.remove(); sel.innerHTML += instruments.map(s => '<option value="' + escapeHtml(s) + '">' + escapeHtml(s) + '</option>').join('');
    }
  }

  async function fetchStrikes(exchange, instrument) {
    try { const j = await fetchJson('/api/scripts/strikes?exchange=' + encodeURIComponent(exchange) + '&instrument=' + encodeURIComponent(instrument)); return Array.isArray(j?.strikes) ? j.strikes : (Array.isArray(j) ? j : []); } catch (e) { console.debug('fetchStrikes failed', e); return []; }
  }

  async function fetchExpiries(exchange, instrument, strike) {
    try { const j = await fetchJson('/api/scripts/expiries?exchange=' + encodeURIComponent(exchange) + '&instrument=' + encodeURIComponent(instrument) + '&strikePrice=' + encodeURIComponent(strike)); return Array.isArray(j?.expiries) ? j.expiries : (Array.isArray(j) ? j : []); } catch (e) { console.debug('fetchExpiries failed', e); return []; }
  }

  // --- Edit modal ---
  function createEditModalIfNeeded() {
    if (document.getElementById('adminEditModal')) return;
    const modal = document.createElement('div'); modal.id = 'adminEditModal'; modal.style.cssText = 'position:fixed;left:0;top:0;width:100%;height:100%;display:none;align-items:center;justify-content:center;background:rgba(0,0,0,0.35);z-index:9999;';
    modal.innerHTML = '<div style="background:#fff;padding:16px;border-radius:6px;min-width:320px;max-width:520px;">' +
      '<h3 id="adminEditModalTitle">Edit</h3>' +
      '<div style="margin-bottom:8px"><label>Entry Price</label><br/><input id="modal_entryPrice" type="number" step="0.01" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label>Stop Loss</label><br/><input id="modal_stopLoss" type="number" step="0.01" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label>Target1</label><br/><input id="modal_target1" type="number" step="0.01" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label>Target2</label><br/><input id="modal_target2" type="number" step="0.01" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label>Target3</label><br/><input id="modal_target3" type="number" step="0.01" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label>Quantity</label><br/><input id="modal_quantity" type="number" min="1" style="width:100%"/></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_intraday" type="checkbox"/> Same-day exit managed by app</label></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_tslEnabled" type="checkbox"/> Enable TSL (partial booking)</label></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_useSpotPrice" type="checkbox"/> Use Spot Price (All)</label></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_useSpotForEntry" type="checkbox"/> Spot for Entry</label></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_useSpotForSl" type="checkbox"/> Spot for SL</label></div>' +
      '<div style="margin-bottom:8px"><label><input id="modal_useSpotForTarget" type="checkbox"/> Spot for Target</label></div>' +
      '<div style="text-align:right;margin-top:8px"><button id="modalCancel" class="btn">Cancel</button> <button id="modalSave" class="btn primary">Save</button></div>' +
      '</div>';
    document.body.appendChild(modal);
    document.getElementById('modalCancel').addEventListener('click', function () { modal.style.display = 'none'; });
  }

  function openEditModal(title, values, onSave) {
    createEditModalIfNeeded(); const modal = document.getElementById('adminEditModal'); document.getElementById('adminEditModalTitle').innerText = title || 'Edit';
    document.getElementById('modal_entryPrice').value = values.entryPrice != null ? values.entryPrice : '';
    document.getElementById('modal_stopLoss').value = values.stopLoss != null ? values.stopLoss : '';
    document.getElementById('modal_target1').value = values.target1 != null ? values.target1 : '';
    document.getElementById('modal_target2').value = values.target2 != null ? values.target2 : '';
    document.getElementById('modal_target3').value = values.target3 != null ? values.target3 : '';
    document.getElementById('modal_quantity').value = values.quantity != null ? values.quantity : '';
    document.getElementById('modal_intraday').checked = !!values.intraday;
    document.getElementById('modal_tslEnabled').checked = !!values.tslEnabled;
    document.getElementById('modal_useSpotPrice').checked = !!values.useSpotPrice;
    document.getElementById('modal_useSpotForEntry').checked = !!values.useSpotForEntry;
    document.getElementById('modal_useSpotForSl').checked = !!values.useSpotForSl;
    document.getElementById('modal_useSpotForTarget').checked = !!values.useSpotForTarget;
    modal.style.display = 'flex';
    const saveBtn = document.getElementById('modalSave'); const newSave = saveBtn.cloneNode(true); saveBtn.parentNode.replaceChild(newSave, saveBtn);
    newSave.addEventListener('click', async function () {
      const payload = {};
      const ep = document.getElementById('modal_entryPrice').value.trim();
      const sl = document.getElementById('modal_stopLoss').value.trim();
      const t1 = document.getElementById('modal_target1').value.trim();
      const t2 = document.getElementById('modal_target2').value.trim();
      const t3 = document.getElementById('modal_target3').value.trim();
      const q = document.getElementById('modal_quantity').value.trim();
      const intraday = document.getElementById('modal_intraday').checked;
      const tslEnabled = document.getElementById('modal_tslEnabled').checked;
      const useSpotPrice = document.getElementById('modal_useSpotPrice').checked;
      const useSpotForEntry = document.getElementById('modal_useSpotForEntry').checked;
      const useSpotForSl = document.getElementById('modal_useSpotForSl').checked;
      const useSpotForTarget = document.getElementById('modal_useSpotForTarget').checked;

      if (ep !== '') payload.entryPrice = Number(ep);
      if (sl !== '') payload.stopLoss = Number(sl);
      if (t1 !== '') payload.target1 = Number(t1);
      if (t2 !== '') payload.target2 = Number(t2);
      if (t3 !== '') payload.target3 = Number(t3);
      if (q !== '') payload.quantity = Number(q);
      payload.intraday = intraday;
      payload.tslEnabled = tslEnabled;
      payload.useSpotPrice = useSpotPrice;
      payload.useSpotForEntry = useSpotForEntry;
      payload.useSpotForSl = useSpotForSl;
      payload.useSpotForTarget = useSpotForTarget;

      try { await onSave(payload); modal.style.display = 'none'; } catch (e) { alert('Save failed: ' + (e && e.message ? e.message : e)); }
    });
  }

  // --- Trade audit dialog ---
  function createTradeAuditModalIfNeeded() {
    if (document.getElementById('tradeAuditModal')) return;
    const modal = document.createElement('div');
    modal.id = 'tradeAuditModal';
    modal.style.cssText = 'position:fixed;inset:0;display:none;align-items:center;justify-content:center;background:rgba(0,0,0,0.45);z-index:10000;padding:24px;box-sizing:border-box;';
    modal.innerHTML = '<div role="dialog" aria-modal="true" aria-labelledby="tradeAuditModalTitle" style="background:#fff;border-radius:8px;width:min(900px,100%);max-height:90vh;display:flex;flex-direction:column;box-shadow:0 12px 40px rgba(0,0,0,.28)">' +
      '<div style="display:flex;align-items:center;justify-content:space-between;padding:16px 18px;border-bottom:1px solid #e5e7eb"><h3 id="tradeAuditModalTitle" style="margin:0">Trade Audit</h3><button id="tradeAuditModalClose" class="btn" aria-label="Close audit dialog">Close</button></div>' +
      '<div id="tradeAuditModalBody" style="padding:16px 18px;overflow:auto"></div>' +
      '</div>';
    document.body.appendChild(modal);
    document.getElementById('tradeAuditModalClose').addEventListener('click', function () { modal.style.display = 'none'; });
    modal.addEventListener('click', function (event) { if (event.target === modal) modal.style.display = 'none'; });
  }

  function auditValue(value) {
    return value == null || value === '' ? '-' : escapeHtml(String(value));
  }

  function auditTime(value) {
    if (!value) return '-';
    const date = new Date(value);
    return isNaN(date.getTime()) ? escapeHtml(String(value)) : escapeHtml(date.toLocaleString());
  }

  function auditQuote(event) {
    const quote = [];
    if (event.spotPrice != null) quote.push('Spot ' + event.spotPrice);
    if (event.optionLtp != null) quote.push('LTP ' + event.optionLtp);
    if (event.bestBid != null) quote.push('Bid ' + event.bestBid);
    if (event.bestAsk != null) quote.push('Ask ' + event.bestAsk);
    return quote.length ? quote.join(' · ') : '-';
  }

  async function openTradeAuditDialog(title, filter) {
    createTradeAuditModalIfNeeded();
    const modal = document.getElementById('tradeAuditModal');
    const heading = document.getElementById('tradeAuditModalTitle');
    const body = document.getElementById('tradeAuditModalBody');
    heading.innerText = title || 'Trade Audit';
    body.innerHTML = '<div style="color:#64748b">Loading audit events…</div>';
    modal.style.display = 'flex';
    try {
      const query = filter && filter.triggerRequestId != null
        ? 'triggerRequestId=' + encodeURIComponent(filter.triggerRequestId)
        : 'tradeId=' + encodeURIComponent(filter && filter.tradeId != null ? filter.tradeId : '');
      const events = await fetchJson('/api/trades/audit?' + query);
      if (!Array.isArray(events) || events.length === 0) {
        body.innerHTML = '<div style="color:#64748b">No audit events have been recorded for this item yet.</div>';
        return;
      }
      body.innerHTML = events.map(function (event) {
        const contract = [event.optionType, event.strikePrice != null ? event.strikePrice : null, event.expiry].filter(function (value) { return value != null && value !== ''; }).join(' ');
        const outcomeColor = String(event.outcome || '').toUpperCase() === 'REJECTED' || String(event.outcome || '').toUpperCase() === 'ERROR' ? '#b91c1c' : '#166534';
        return '<article style="border-left:4px solid ' + outcomeColor + ';background:#f8fafc;margin:0 0 12px;padding:12px 14px;border-radius:4px">' +
          '<div style="display:flex;gap:10px;justify-content:space-between;flex-wrap:wrap"><strong>' + auditValue(event.eventType) + '</strong><span style="color:' + outcomeColor + ';font-weight:600">' + auditValue(event.outcome) + '</span></div>' +
          '<div style="font-size:12px;color:#64748b;margin-top:3px">' + auditTime(event.occurredAt) + ' · ' + auditValue(event.strategyId || event.source) + '</div>' +
          '<div style="margin-top:8px"><strong>Reason:</strong> ' + auditValue(event.reason) + '</div>' +
          '<div style="margin-top:5px;color:#334155"><strong>Instrument:</strong> ' + auditValue(event.symbol) + (contract ? ' · ' + auditValue(contract) : '') + '</div>' +
          '<div style="margin-top:5px;color:#334155"><strong>Quote:</strong> ' + auditValue(auditQuote(event)) + '</div>' +
          (event.details ? '<details style="margin-top:8px"><summary style="cursor:pointer">Details</summary><pre style="white-space:pre-wrap;word-break:break-word;margin:6px 0 0;font:12px/1.45 monospace">' + auditValue(event.details) + '</pre></details>' : '') +
          '</article>';
      }).join('');
    } catch (error) {
      body.innerHTML = '<div style="color:#b91c1c">Could not load audit events: ' + auditValue(error && error.message ? error.message : error) + '</div>';
    }
  }

  // --- Loaders ---
  async function loadRequestedOrdersForUser(userId, page, scope) {
    const uid = userId || window.selectedUserId; const tbody = document.querySelector('#user-requests-table tbody'); if (!tbody) return; tbody.innerHTML = '';
    const loadSeq = ++requestLoadSeq;
    if (typeof page === 'number') currentRequestPage = page;
    const orderScope = scope || currentTradeScope();
    if (!uid) { tbody.innerHTML = '<tr><td colspan="15">No user selected</td></tr>'; updateRequestPaginationUI(null); return; }
    try {
      const responseData = await fetchJson('/api/orders/requests?userId=' + encodeURIComponent(uid) + '&scope=' + encodeURIComponent(orderScope) + '&page=' + currentRequestPage + '&size=' + requestPageSize);
      if (loadSeq !== requestLoadSeq) return;
      let data = [], pageInfo = null;
      if (responseData && Array.isArray(responseData.content)) {
          data = responseData.content;
          pageInfo = { number: responseData.number, totalPages: responseData.totalPages, first: responseData.first, last: responseData.last };
      } else if (Array.isArray(responseData)) {
          data = responseData;
      }

      if (!Array.isArray(data) || data.length === 0) { tbody.innerHTML = '<tr><td colspan="15">No requests</td></tr>'; updateRequestPaginationUI(pageInfo); return; }
      const seen = new Set(); const uniq = [];
      for (const r of data) { const rid = r && (r.id || r.requestId || r.request_id); if (!rid) { uniq.push(r); continue; } if (seen.has(rid)) continue; seen.add(rid); uniq.push(r); }

      const underlyingMap = { NF: 'NSE', BF: 'BSE', NC: 'NSE', BC: 'BSE' };
      const optionMap = { NF: 'NFO', BF: 'BFO' };
      const keySet = new Set();

      for (const r of uniq) {
        const tr = document.createElement('tr');
        const id = r.id || '';
        const rowScripCode = r.scripCode || r.scrip_code || r.scripCodeStr || r.scrip;
        if (rowScripCode) tr.setAttribute('data-scrip-code', String(rowScripCode));

        const symbol = r.instrument || r.symbol || r.tradingSymbol || '-';
        const exchange = (r.exchange == null || r.exchange === '' || r.exchange === 'null') ? null : r.exchange;
        const strike = r.strikePrice != null ? r.strikePrice : (r.strike || '');
        const optType = r.optionType || r.option_type || '';
        const entry = r.entryPrice != null ? r.entryPrice : (r.entry || '-');
        const sl = r.stopLoss != null ? r.stopLoss : (r.stop_loss || '-');
        const t1 = r.target1 != null ? r.target1 : (r.t1 || '-');
        const qty = r.quantity != null ? r.quantity : (r.qty || '-');
        const status = r.status || r.requestStatus || '-';
        const createdAt = r.createdAt || r.created_at || null;

        // Action cell
        const actionCell = document.createElement('td'); actionCell.className='trade-actions-cell';
        const auditBtn = document.createElement('button'); auditBtn.className = 'btn small'; auditBtn.style.marginRight = '6px'; auditBtn.innerText = 'Audit';
        auditBtn.addEventListener('click', function () { openTradeAuditDialog('Audit — Request ' + id, { triggerRequestId: id }); }); actionCell.appendChild(auditBtn);
        const editBtn = document.createElement('button'); editBtn.className = 'btn small'; editBtn.style.marginRight = '6px'; editBtn.innerText = 'Edit';
        editBtn.addEventListener('click', function () {
          openEditModal('Edit Request ' + id, {
              entryPrice: r.entryPrice, intraday: r.intraday, tslEnabled: r.tslEnabled, stopLoss: r.stopLoss, target1: r.target1, target2: r.target2, target3: r.target3, quantity: r.quantity,
              useSpotPrice: r.useSpotPrice, useSpotForEntry: r.useSpotForEntry, useSpotForSl: r.useSpotForSl, useSpotForTarget: r.useSpotForTarget
          }, async function (payload) {
            if (Object.keys(payload).length === 0) throw new Error('No changes'); await ensureCsrf(); await fetchJson('/api/trades/request/' + id, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) }); await loadRequestedOrdersForUser(uid);
          });
        }); actionCell.appendChild(editBtn);

        const moveBtn = document.createElement('button'); moveBtn.className = 'btn small'; moveBtn.style.marginRight = '6px'; moveBtn.innerText = 'Move SL to Cost';
        moveBtn.addEventListener('click', async function () { const entryPrice = r.entryPrice != null ? r.entryPrice : (r.entry || null); if (entryPrice == null) { alert('No entry'); return; } await ensureCsrf(); await fetchJson('/api/trades/request/' + id, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ stopLoss: Number(entryPrice) }) }); await loadRequestedOrdersForUser(uid); }); actionCell.appendChild(moveBtn);

        const cancelBtn = document.createElement('button'); cancelBtn.className = 'btn small danger'; cancelBtn.style.marginRight = '6px'; cancelBtn.innerText = 'Cancel';
        cancelBtn.addEventListener('click', async function () { if (!confirm('Cancel request id ' + id + '?')) return; await ensureCsrf(); await fetchJson('/api/trades/cancel-request/' + id + '?userId=' + encodeURIComponent(uid), { method: 'POST' }); await loadRequestedOrdersForUser(uid); }); actionCell.appendChild(cancelBtn);

        // Keep manual trigger available so same request can be re-triggered if needed.
        if (String(status).toUpperCase() !== 'EXECUTED') {
          const trig = document.createElement('button'); trig.className = 'btn small'; trig.innerText = 'Trigger';
          trig.addEventListener('click', async function () {
            trig.disabled = true;
            try {
              await ensureCsrf();
              const brokerId = await resolveBrokerForUser(uid);
              const url = window.isAdminSession
                ? (brokerId ? ('/admin/trigger/' + id + '?brokerCredentialsId=' + encodeURIComponent(brokerId)) : ('/admin/trigger/' + id))
                : ('/api/trades/trigger/' + id);
              const res = await fetchJson(url, { method: 'POST' });
              if (res && typeof res === 'object' && String(res.status).toLowerCase() === 'rejected') {
                alert((res.reason ? ('Rejected: ' + res.reason) : (res.message || 'Order rejected')));
                try { prefillPlaceOrderFormFromRequestRow(r); } catch (e) { }
              }
              await loadRequestedOrdersForUser(uid); await loadExecutedForUser(uid); await loadAnalyticsForUser(uid);
            } catch (e) { alert('Trigger failed: ' + (e && e.message ? e.message : e)); } finally { trig.disabled = false; }
          });
          actionCell.appendChild(trig);
        }

        tr.innerHTML = '<td>' + escapeHtml(id) + '</td>' +
                       '<td class="trade-date-cell">' + escapeHtml(formatAnalyticsDateTime(createdAt)) + '</td>' +
                       tradeScopeCellHtml(r) +
                       '<td><button type="button" class="symbol-chart-link" title="Open request chart">' + escapeHtml(String(symbol)) + '</button></td>' +
                       '<td>' + escapeHtml(String(exchange || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(strike || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(optType || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(entry)) + '</td>' +
                       '<td>' + escapeHtml(String(sl)) + '</td>' +
                       '<td>' + escapeHtml(String(t1)) + '</td>' +
                       '<td>' + escapeHtml(String(window.StrategyRunView.signedQuantity(r,qty))) + '</td>' +
                       '<td class="trade-status-cell">' + escapeHtml(String(status)) + '</td>';
        if(window.StrategyRunView) {
          tr.querySelector('.trade-date-cell').replaceChildren(window.StrategyRunView.timestamp(createdAt));
          tr.querySelector('.trade-status-cell').replaceChildren(window.StrategyRunView.statusTag(status,r.reason));
        }
        tr.appendChild(actionCell);

        const chartBtn = tr.querySelector('.symbol-chart-link');
        if (chartBtn) chartBtn.addEventListener('click', function () { openRequestChart(r); });

        // LTP Cells
        const ltpTd = document.createElement('td'); ltpTd.innerText = '-'; tr.appendChild(ltpTd);
        const spotLtpTd = document.createElement('td'); spotLtpTd.innerText = '-'; tr.appendChild(spotLtpTd);

        // Determine Keys
        let spotKey = null;
        let tradedKey = null;
        if (exchange) {
            const ex = String(exchange).toUpperCase();
            spotKey = (underlyingMap[ex] || ex) + ':' + symbol;
            if (strike && strike !== '') {
                const mapped = (optionMap[ex] || ex);
                tradedKey = mapped + ':' + symbol + (r.expiry ? r.expiry : '') + strike + (r.optionType ? r.optionType : '');
            } else {
                // Cash/Spot trade
                tradedKey = spotKey;
            }
        } else {
            // Fallback
            spotKey = 'NSE:' + symbol;
            tradedKey = spotKey;
        }

        if (spotKey) {
            spotLtpTd.setAttribute('data-ltp-key', spotKey);
            const spotScripCode = r.spotScripCode || r.spot_scrip_code || r.underlyingScripCode || r.underlying_scrip_code || null;
            if (spotScripCode != null && spotScripCode !== '') spotLtpTd.setAttribute('data-ltp-scrip', String(spotScripCode));
            keySet.add(spotKey);
        }
        if (tradedKey) {
            ltpTd.setAttribute('data-ltp-key', tradedKey);
            if (rowScripCode != null && rowScripCode !== '') ltpTd.setAttribute('data-ltp-scrip', String(rowScripCode));
            keySet.add(tradedKey);
        }
        applyCachedLtpToCell(ltpTd, tradedKey, rowScripCode);
        applyCachedLtpToCell(spotLtpTd, spotKey, r.spotScripCode || r.spot_scrip_code || r.underlyingScripCode || r.underlying_scrip_code || null);

        tbody.appendChild(tr);
      }

      if (keySet.size > 0) {
        const map = await batchFetchMstockLtp(Array.from(keySet));
        applyLtpMap(map);
      }
      updateRequestPaginationUI(pageInfo);
    } catch (e) { if (loadSeq !== requestLoadSeq) return; console.error('Failed to load requests', e); tbody.innerHTML = '<tr><td colspan="15">Error loading requests</td></tr>'; updateRequestPaginationUI(null); }
  }

  function updateRequestPaginationUI(pageInfo) {
      const prevBtn = document.getElementById('request-prev-btn');
      const nextBtn = document.getElementById('request-next-btn');
      const infoSpan = document.getElementById('request-page-info');
      if (!prevBtn || !nextBtn || !infoSpan) return;
      if (!pageInfo) { prevBtn.disabled = true; nextBtn.disabled = true; infoSpan.innerText = ''; return; }
      prevBtn.disabled = pageInfo.first;
      nextBtn.disabled = pageInfo.last;
      infoSpan.innerText = 'Page ' + (pageInfo.number + 1) + ' of ' + pageInfo.totalPages;
  }

  function wireRequestPagination() {
      const prevBtn = document.getElementById('request-prev-btn');
      const nextBtn = document.getElementById('request-next-btn');
      if (prevBtn) prevBtn.addEventListener('click', function() { if (currentRequestPage > 0) loadRequestedOrdersForUser(window.selectedUserId, currentRequestPage - 1, currentTradeScope()); });
      if (nextBtn) nextBtn.addEventListener('click', function() { loadRequestedOrdersForUser(window.selectedUserId, currentRequestPage + 1, currentTradeScope()); });
  }

  async function loadExecutedForUser(userId, filterStatuses, page, scope) {
    const uid = userId || window.selectedUserId;
    const tbody = document.querySelector('#user-executed-table tbody');
    if (!tbody) return;
    tbody.innerHTML = '';
    const loadSeq = ++execLoadSeq;

    if (typeof page === 'number') currentExecPage = page;
    const tradeScope = scope || currentTradeScope();
    if (!uid) { tbody.innerHTML = '<tr><td colspan="17">No user selected</td></tr>'; updatePaginationUI(null); return; }
    window.StrategyRunView?.mount(document.getElementById('adminStrategyRuns'),async(url,method,body)=>{if(method)await ensureCsrf();return fetchJson(url,method?{method,body:JSON.stringify(body)}:undefined);},uid);
    loadExecutionSourcesForUser(uid, tradeScope).catch(function(){});

    try {
      let url = '/api/orders/executed?userId=' + encodeURIComponent(uid) + '&scope=' + encodeURIComponent(tradeScope) + '&page=' + currentExecPage + '&size=' + execPageSize;
      if (filterStatuses && filterStatuses.length > 0) filterStatuses.forEach(s => { url += '&status=' + encodeURIComponent(s); });
      const sourceFilter = document.getElementById('executionSourceFilter');
      if (sourceFilter && sourceFilter.value) url += '&source=' + encodeURIComponent(sourceFilter.value);

      const responseData = await fetchJson(url);
      if (loadSeq !== execLoadSeq) return;
      let data = [], pageInfo = null;
      if (responseData && Array.isArray(responseData.content)) {
          data = responseData.content;
          pageInfo = { number: responseData.number, totalPages: responseData.totalPages, first: responseData.first, last: responseData.last };
      } else if (Array.isArray(responseData)) {
          data = responseData;
      }

      if (data.length === 0) {
        tbody.innerHTML = '<tr><td colspan="17">No executed trades</td></tr>';
        refreshDayPnlSummary(uid, tradeScope, true).catch(function(){});
        updatePaginationUI(pageInfo);
        return;
      }

      const seen = new Set(); const uniq = [];
      for (const t of data) { const tid = t && (t.id || t.tradeId); if (!tid) { uniq.push(t); continue; } if (seen.has(tid)) continue; seen.add(tid); uniq.push(t); }

      const underlyingMap = { NF: 'NSE', BF: 'BSE', NC: 'NSE', BC: 'BSE' };
      const optionMap = { NF: 'NFO', BF: 'BFO' };
      const keySet = new Set();

      for (const t of uniq) {
        const tr = document.createElement('tr');
        const id = t.id || '';
        const rowScripCode = t.scripCode || t.scrip_code || t.scrip || t.tradingScripCode;
        if (rowScripCode) tr.setAttribute('data-scrip-code', String(rowScripCode));

        const symbol = t.instrument || t.symbol || t.tradingSymbol || '-';
        const exchange = (t.exchange == null || t.exchange === '' || t.exchange === 'null') ? null : t.exchange;
        const strike = t.strikePrice != null ? t.strikePrice : (t.strike || '');
        const optType = t.optionType || t.option_type || '';
        const entry = t.entryPrice != null ? t.entryPrice : (t.entry || '-');
        const sl = t.stopLoss != null ? t.stopLoss : (t.stop_loss || '-');
        const t1 = t.target1 != null ? t.target1 : (t.t1 || '-');
        const qty = t.quantity != null ? t.quantity : (t.qty || '-');
        const status = t.status || '-';
        const source = typeof t.source === 'string' && t.source.trim() ? t.source.trim() : 'Unspecified';
        const setupDate = t.triggeredAt || t.triggered_at || t.entryAt || t.entry_at || null;
        const statusUpper = String(status).toUpperCase();
        const pnlEntry = t.actualEntryPrice != null ? t.actualEntryPrice : (t.entryPrice != null ? t.entryPrice : (t.entry || null));

        const actionCell = document.createElement('td'); actionCell.className='trade-actions-cell';
        const auditBtn = document.createElement('button'); auditBtn.className = 'btn small'; auditBtn.style.marginRight = '4px'; auditBtn.innerText = 'Audit';
        auditBtn.addEventListener('click', function () {
          const requestId = t.triggerRequestId != null ? t.triggerRequestId : (t.trigger_request_id != null ? t.trigger_request_id : null);
          openTradeAuditDialog('Audit — Trade ' + id, requestId != null ? { triggerRequestId: requestId } : { tradeId: id });
        });
        const forbidden = new Set(['REJECTED', 'EXITED_SUCCESS', 'EXIT_FAILED', 'EXITED_FAILURE', 'EXITED']);
        if (!forbidden.has(statusUpper)) {
          const editBtn = document.createElement('button'); editBtn.className = 'btn small'; editBtn.innerText = 'Edit';
          editBtn.addEventListener('click', function () { openEditModal('Edit Trade ' + id, { entryPrice: t.entryPrice, intraday: t.intraday, tslEnabled: t.tslEnabled, stopLoss: t.stopLoss, target1: t.target1, target2: t.target2, target3: t.target3, quantity: t.quantity, useSpotPrice: t.useSpotPrice, useSpotForEntry: t.useSpotForEntry, useSpotForSl: t.useSpotForSl, useSpotForTarget: t.useSpotForTarget }, async function (payload) { if (Object.keys(payload).length === 0) throw new Error('No changes'); if (window.selectedUserId) payload.userId = window.selectedUserId; await ensureCsrf(); await fetchJson('/api/trades/execution/' + id, { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload) }); await loadExecutedForUser(uid, getSelectedStatuses()); await loadAnalyticsForUser(uid); }); }); actionCell.appendChild(editBtn);
          const moveBtn = document.createElement('button'); moveBtn.className = 'btn small'; moveBtn.style.marginLeft = '4px'; moveBtn.innerText = 'Move SL to Cost';
          moveBtn.addEventListener('click', async function () {
            const spotBasedSl = t.useSpotForSl === true || (t.useSpotForSl == null && t.useSpotPrice === true);
            let reference = null;
            if (spotBasedSl) {
              reference = prompt('Move SL to which cost basis? Enter SPOT for the original spot entry, or PREMIUM for the actual option entry premium.', 'SPOT');
              if (reference === null) return;
              reference = String(reference).trim().toUpperCase();
              if (reference !== 'SPOT' && reference !== 'PREMIUM') { alert('Please choose SPOT or PREMIUM.'); return; }
              if (reference === 'PREMIUM' && !confirm('Premium break-even includes estimated round-trip charges and can exit immediately if the option premium is already at or below that level. Continue?')) return;
            }
            await ensureCsrf();
            try {
              const suffix = reference ? '?reference=' + encodeURIComponent(reference) : '';
              const message = await fetchJson('/api/trades/move-sl-to-cost/' + id + suffix, { method: 'POST' });
              if (typeof message === 'string') alert(message);
              setTimeout(function () { try { loadExecutedForUser(uid, getSelectedStatuses()); } catch (e) { } }, 800);
            } catch(e) { alert('Failed to move SL to cost: ' + (e && e.message ? e.message : e)); }
          }); actionCell.appendChild(moveBtn);
          const modifyExitBtn = document.createElement('button'); modifyExitBtn.className = 'btn small'; modifyExitBtn.style.marginLeft = '4px'; modifyExitBtn.innerText = 'Modify Exit';
          modifyExitBtn.addEventListener('click', async function () {
            const price = prompt('Enter new exit price for trade ' + id + ':');
            if (price === null) return;
            const trimmed = String(price).trim();
            if (!trimmed) { alert('Price is required.'); return; }
            const parsed = Number(trimmed);
            if (!isFinite(parsed) || parsed <= 0) { alert('Please enter a valid positive number.'); return; }
            await ensureCsrf();
            try {
              await fetchJson('/api/trades/exit-order/' + id + '/modify', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ price: parsed })
              });
              setTimeout(function () { try { loadExecutedForUser(uid, getSelectedStatuses()); refreshAnalyticsForSelectedUser(); } catch (e) { } }, 800);
            } catch (e) {
              alert('Failed to modify exit order: ' + (e && e.message ? e.message : e));
            }
          }); actionCell.appendChild(modifyExitBtn);
          const closeBtn = document.createElement('button'); closeBtn.className = 'btn small danger'; closeBtn.style.marginLeft = '4px'; closeBtn.innerText = 'Close';
          closeBtn.addEventListener('click', async function () {
            const price = prompt('Enter price to close trade ' + id + ' (optional):');
            if (price === null) return;
            const trimmedPrice = String(price).trim();
            if (trimmedPrice !== '') {
              const parsedPrice = Number(trimmedPrice);
              if (!isFinite(parsedPrice) || parsedPrice <= 0) {
                alert('Please enter a valid positive price.');
                return;
              }
            }
            const exitOrderStatus = promptManualCloseOrderStatus(id, trimmedPrice !== '');
            if (exitOrderStatus === null) return;
            await ensureCsrf();
            const params = new URLSearchParams();
            if (trimmedPrice !== '') params.set('price', trimmedPrice);
            params.set('exitOrderStatus', exitOrderStatus);
            const url = '/api/trades/square-off/' + id + '?' + params.toString();
            await fetchJson(url, { method: 'POST' });
            setTimeout(function () { try { loadExecutedForUser(uid, getSelectedStatuses()); refreshAnalyticsForSelectedUser(); } catch (e) { } }, 800);
          }); actionCell.appendChild(closeBtn);
          if (['EXECUTED', 'EXIT_TRIGGERED', 'EXIT_ORDER_PLACED', 'TARGET_ORDER_PLACED'].includes(statusUpper) && !t.intraday) {
            const resetBtn = document.createElement('button'); resetBtn.className = 'btn small'; resetBtn.style.marginLeft = '4px'; resetBtn.innerText = 'Reset to Executed';
            resetBtn.title = 'Checks the broker order first. Resets only when the exit order is inactive.';
            resetBtn.addEventListener('click', async function () {
              if (!confirm('Reset trade ' + id + ' to EXECUTED? This only succeeds if its broker exit order is inactive.')) return;
              await ensureCsrf();
              try {
                const message = await fetchJson('/api/trades/execution/' + id + '/reset-to-executed', { method: 'POST' });
                alert(typeof message === 'string' ? message : 'Trade reset to EXECUTED.');
                await loadExecutedForUser(uid, getSelectedStatuses(), currentExecPage, currentTradeScope());
              } catch (e) {
                alert('Reset was not completed: ' + (e && e.message ? e.message : e));
              }
            }); actionCell.appendChild(resetBtn);
          }
        }
        if (statusUpper === 'EXIT_FAILED' && t.intraday === false) {
          const reset = document.createElement('button'); reset.className='btn small'; reset.textContent='Reset to Executed';
          reset.onclick=async()=>{
            if(!confirm('Check broker order and reset trade '+id+' only if it has zero fills and is inactive?'))return;
            try {await ensureCsrf();await fetchJson('/api/trades/execution/'+id+'/reset-to-executed',{method:'POST'});await loadExecutedForUser(uid,getSelectedStatuses(),currentExecPage,currentTradeScope());}
            catch(error){alert('Reset was not completed: '+error.message);}
          };
          actionCell.appendChild(reset);
        }
        actionCell.appendChild(auditBtn);

        tr.innerHTML = '<td>' + escapeHtml(id) + '</td>' +
                       '<td class="trade-date-cell">' + escapeHtml(formatAnalyticsDateTime(setupDate)) + '</td>' +
                       tradeScopeCellHtml(t) +
                       '<td class="trade-source-cell"></td>' +
                       '<td class="trade-status-cell">' + escapeHtml(String(status)) + '</td>' +
                       '<td><button type="button" class="symbol-chart-link" title="Open trading setup chart">' + escapeHtml(String(symbol)) + '</button></td>' +
                       '<td>' + escapeHtml(String(exchange || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(strike || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(optType || '-')) + '</td>' +
                       '<td>' + escapeHtml(String(entry)) + '</td>' +
                       '<td>' + escapeHtml(String(sl)) + '</td>' +
                       '<td>' + escapeHtml(String(t1)) + '</td>' +
                       '<td>' + escapeHtml(String(window.StrategyRunView.signedQuantity(t,qty))) + '</td>';
        if(window.StrategyRunView) {
          tr.querySelector('.trade-date-cell').replaceChildren(window.StrategyRunView.timestamp(setupDate));
          tr.querySelector('.trade-status-cell').replaceChildren(window.StrategyRunView.statusTag(status,t.reason));
          tr.querySelector('.trade-source-cell').append(window.StrategyRunView.sourceTag(source));
        } else tr.querySelector('.trade-source-cell').textContent=source;
        tr.appendChild(actionCell);

        const chartBtn = tr.querySelector('.symbol-chart-link');
        if (chartBtn) chartBtn.addEventListener('click', function () { openRequestChart(t, 'Trading Setup'); });

        const ltpTd = document.createElement('td'); ltpTd.innerText = '-'; tr.appendChild(ltpTd);
        const spotLtpTd = document.createElement('td'); spotLtpTd.innerText = '-'; tr.appendChild(spotLtpTd);
        const pnlTd = document.createElement('td'); pnlTd.innerText = '-'; tr.appendChild(pnlTd);

        // Store data for PNL
        try { tr.setAttribute('data-entry', (pnlEntry != null && pnlEntry !== '-' ? String(pnlEntry) : '')); } catch (e) {}
        try { tr.setAttribute('data-qty', (qty != null && qty !== '-' ? String(qty) : '')); } catch (e) {}
        try { tr.setAttribute('data-status', statusUpper); } catch (e) {}

        // Final PNL logic
        let finalPnl = (t.finalPnl != null ? t.finalPnl : (t.realizedPnl != null ? t.realizedPnl : (t.pnl != null ? t.pnl : null)));
        if (statusUpper === 'EXITED_SUCCESS' || (!LIVE_PNL_STATUSES.has(statusUpper) && finalPnl != null)) {
             if (finalPnl != null && !isNaN(finalPnl)) {
                 pnlTd.innerText = Number(finalPnl).toFixed(2);
                 updatePnlStyle(pnlTd, finalPnl);
             } else if (finalPnl != null) {
                 pnlTd.innerText = String(finalPnl);
             }
        }

        // Determine Keys
        let spotKey = null;
        let tradedKey = null;
        if (exchange) {
            const ex = String(exchange).toUpperCase();
            spotKey = (underlyingMap[ex] || ex) + ':' + symbol;
            if (strike && strike !== '') {
                const mapped = (optionMap[ex] || ex);
                tradedKey = mapped + ':' + symbol + (t.expiry ? t.expiry : '') + strike + (t.optionType ? t.optionType : '');
            } else {
                tradedKey = spotKey;
            }
        } else {
            spotKey = 'NSE:' + symbol;
            tradedKey = spotKey;
        }

        if (spotKey) {
            spotLtpTd.setAttribute('data-ltp-key', spotKey);
            const spotScripCode = t.spotScripCode || t.spot_scrip_code || t.underlyingScripCode || t.underlying_scrip_code || null;
            if (spotScripCode != null && spotScripCode !== '') spotLtpTd.setAttribute('data-ltp-scrip', String(spotScripCode));
            keySet.add(spotKey);
        }
        if (tradedKey) {
            ltpTd.setAttribute('data-ltp-key', tradedKey);
            if (rowScripCode != null && rowScripCode !== '') ltpTd.setAttribute('data-ltp-scrip', String(rowScripCode));
            // PNL always uses traded key
            pnlTd.setAttribute('data-pnl-key', tradedKey);
            keySet.add(tradedKey);
        }
        if(LIVE_PNL_STATUSES.has(statusUpper) && t.runningPnl!=null && Number.isFinite(Number(t.runningPnl))) {
            pnlTd.innerText=Number(t.runningPnl).toFixed(2);updatePnlStyle(pnlTd,t.runningPnl);
            pnlTd.title=(t.runningPnlSource || 'Last known price')+' · observed '+new Date(t.runningPnlAsOf).toLocaleString('en-IN');
            if(t.lastKnownPrice!=null)ltpTd.innerText=Number(t.lastKnownPrice).toFixed(2);
            ltpTd.title=pnlTd.title;
            pnlTd.dataset.serverPnl='true';ltpTd.dataset.serverPnl='true';
        }
        applyCachedLtpToCell(ltpTd, tradedKey, rowScripCode);
        applyCachedLtpToCell(spotLtpTd, spotKey, t.spotScripCode || t.spot_scrip_code || t.underlyingScripCode || t.underlying_scrip_code || null);
        applyCachedPnlToElement(pnlTd, tradedKey, rowScripCode);

        tbody.appendChild(tr);
      }

      if (keySet.size > 0) {
        const map = await batchFetchMstockLtp(Array.from(keySet));
        applyLtpMap(map);
      }
      refreshDayPnlSummary(uid, tradeScope, true).catch(function(){});
      updatePaginationUI(pageInfo);
    } catch (e) { if (loadSeq !== execLoadSeq) return; console.error('Failed to load executed trades', e); tbody.innerHTML = '<tr><td colspan="17">Error loading executed trades</td></tr>'; updatePaginationUI(null); }
  }

  function updatePaginationUI(pageInfo) {
      const prevBtn = document.getElementById('exec-prev-btn');
      const nextBtn = document.getElementById('exec-next-btn');
      const infoSpan = document.getElementById('exec-page-info');
      if (!prevBtn || !nextBtn || !infoSpan) return;
      if (!pageInfo) { prevBtn.disabled = true; nextBtn.disabled = true; infoSpan.innerText = ''; return; }
      prevBtn.disabled = pageInfo.first;
      nextBtn.disabled = pageInfo.last;
      infoSpan.innerText = 'Page ' + (pageInfo.number + 1) + ' of ' + pageInfo.totalPages;
  }

  function wireExecutedPagination() {
      const prevBtn = document.getElementById('exec-prev-btn');
      const nextBtn = document.getElementById('exec-next-btn');
      if (prevBtn) prevBtn.addEventListener('click', function() { if (currentExecPage > 0) loadExecutedForUser(window.selectedUserId, getSelectedStatuses(), currentExecPage - 1, currentTradeScope()); });
      if (nextBtn) nextBtn.addEventListener('click', function() { loadExecutedForUser(window.selectedUserId, getSelectedStatuses(), currentExecPage + 1, currentTradeScope()); });
  }

  function getSelectedStatuses() {
    const sel = document.getElementById('statusFilter');
    if (!sel) return [];
    return Array.from(sel.selectedOptions).map(o => o.value);
  }

  function ensureDefaultStatusSelection() {
    const sel = document.getElementById('statusFilter');
    if (!sel) return;
    const anySelected = Array.from(sel.options).some(opt => opt.selected);
    if (anySelected) return;
    const defaults = new Set(['EXECUTED', 'EXIT_ORDER_PLACED', 'TARGET_ORDER_PLACED']);
    Array.from(sel.options).forEach(opt => {
      if (defaults.has(opt.value)) {
        opt.selected = true;
      }
    });
  }

  function wireStatusFilter() {
    const btn = document.getElementById('applyStatusFilterBtn');
    if (btn) btn.addEventListener('click', function() { if (window.selectedUserId) loadExecutedForUser(window.selectedUserId, getSelectedStatuses(), 0, currentTradeScope()); });
    const source = document.getElementById('executionSourceFilter');
    if (source) source.addEventListener('change', function() { if (window.selectedUserId) loadExecutedForUser(window.selectedUserId, getSelectedStatuses(), 0, currentTradeScope()); });
  }

  // --- LTP helpers ---
  let adminWs = null;
  let pollHandle = null;
  let adminWsReconnectStopped = false;
  let ltpCache = {};

  function stopAdminWsReconnect(reason) {
    adminWsReconnectStopped = true;
    if (pollHandle) {
      clearTimeout(pollHandle);
      pollHandle = null;
    }
    console.warn('admin LTP websocket reconnect stopped: ' + reason);
  }

  function hasAuthenticatedDashboardSession() {
    const session = window.currentSession;
    return !!(session && session.username && session.username !== 'anonymousUser');
  }

  async function canReconnectAdminWs() {
    if (adminWsReconnectStopped) return false;
    try {
      const response = await fetch('/api/user/me', {
        credentials: 'include',
        headers: { 'X-Requested-With': 'XMLHttpRequest' }
      });
      if (response.status === 401 || response.status === 403) {
        window.currentSession = {};
        window.isAdminSession = false;
        stopAdminWsReconnect('authentication expired');
        return false;
      }
      // Only an authentication failure disables reconnecting. Other HTTP failures
      // are treated like transient connectivity problems and keep the retry path.
      return true;
    } catch (e) {
      // A transient network failure should not permanently disable live updates.
      return true;
    }
  }

  function scheduleAdminWsReconnect(delay) {
    if (adminWsReconnectStopped || pollHandle) return;
    pollHandle = setTimeout(function() {
      pollHandle = null;
      startAdminWs();
    }, delay);
  }

  async function batchFetchMstockLtp(keys) {
    const out = {};
    if (!Array.isArray(keys) || keys.length === 0) return out;
    for (const k of keys) {
      if (ltpCache[k] && ltpCache[k].last_price != null) out[k] = ltpCache[k];
    }
    return out;
  }

  async function getLtpFromCacheOrFallback(key) {
    try {
      if (!key) return null;
      if (ltpCache && ltpCache[key] && ltpCache[key].last_price != null) return Number(ltpCache[key].last_price);
      return null;
    } catch (e) { console.debug('getLtpFromCacheOrFallback failed', e); }
    return null;
  }

  function resolveCachedLtpValue(key, scripCode) {
    try {
      if (key && ltpCache && ltpCache[key] && ltpCache[key].last_price != null) {
        return Number(ltpCache[key].last_price);
      }
      if (scripCode != null) {
        const sc = String(scripCode);
        if (ltpCache && ltpCache[sc] && ltpCache[sc].last_price != null) {
          return Number(ltpCache[sc].last_price);
        }
      }
    } catch (e) { console.debug('resolveCachedLtpValue failed', e); }
    return null;
  }

  function applyCachedLtpToCell(el, key, scripCode) {
    try {
      if (!el || el.dataset.serverPnl==='true') return;
      const ltpNum = resolveCachedLtpValue(key, scripCode);
      if (!Number.isNaN(ltpNum) && ltpNum != null) {
        el.innerText = Number(ltpNum).toFixed(2);
      }
    } catch (e) { console.debug('applyCachedLtpToCell failed', e); }
  }

  function applyCachedPnlToElement(el, key, scripCode) {
    try {
      if (!el || el.dataset.serverPnl==='true') return;
      const tr = el.closest('tr');
      if (!tr) return;
      const status = (tr.getAttribute('data-status') || '').toUpperCase();
      if (!LIVE_PNL_STATUSES.has(status)) return;
      const entry = parseFloat(tr.getAttribute('data-entry') || '');
      const qty = parseFloat(tr.getAttribute('data-qty') || '');
      const ltpNum = resolveCachedLtpValue(key, scripCode || tr.getAttribute('data-scrip-code'));
      if (Number.isNaN(entry) || Number.isNaN(qty) || Number.isNaN(ltpNum) || ltpNum == null) return;
      const pnl = qty * (ltpNum - entry);
      el.innerText = Number(pnl).toFixed(2);
      updatePnlStyle(el, pnl);
    } catch (e) { console.debug('applyCachedPnlToElement failed', e); }
  }

  function fetchMStockLtp(params) {
      if (!params || typeof params !== 'object') return Promise.resolve(null);
      const url = new URL('/api/mstock/ltp/by-script', window.location.origin);
      if (params.scripCode != null) url.searchParams.set('scripCode', params.scripCode);
      if (params.exchange) url.searchParams.set('exchange', params.exchange);
      if (params.instrument) url.searchParams.set('instrument', params.instrument);
      if (params.strikePrice != null && params.strikePrice !== '') url.searchParams.set('strikePrice', params.strikePrice);
      if (params.optionType) url.searchParams.set('optionType', params.optionType);
      if (params.expiry) url.searchParams.set('expiry', params.expiry);

      return fetchJson(url.toString()).then(json => {
          if (!json || json.status !== 'success') return null;
          if (json.last_price != null) return Number(json.last_price);
          if (json.data && json.data.last_price != null) return Number(json.data.last_price);
          return null;
      }).catch(() => null);
  }

  function applyLtpMap(map) {
    try {
      if (!map || typeof map !== 'object') return;
      Object.assign(ltpCache, map || {});

      // Update elements bound by key
      document.querySelectorAll('[data-ltp-key]').forEach(function(el) {
        if(el.dataset.serverPnl==='true')return;
        const key = el.getAttribute('data-ltp-key');
        const tr = el.closest('tr');
        const scripCode = el.getAttribute('data-ltp-scrip') || (tr ? tr.getAttribute('data-scrip-code') : null);
        const ltpNum = resolveCachedLtpValue(key, scripCode);
        if (ltpNum != null && !Number.isNaN(ltpNum)) {
          const val = Number(ltpNum).toFixed(2);
          if (el.innerText !== val) el.innerText = val;
        }
      });

      // Update PNL elements bound by key
      document.querySelectorAll('[data-pnl-key]').forEach(function(el) {
        const key = el.getAttribute('data-pnl-key');
        const tr = el.closest('tr');
        const scripCode = tr ? tr.getAttribute('data-scrip-code') : null;
        applyCachedPnlToElement(el, key, scripCode);
      });
      recomputeRunningPnlSummary();
    } catch (e) { console.debug('applyLtpMap failed', e); }
  }

  function startAdminWs() {
    try {
      if (adminWsReconnectStopped || !hasAuthenticatedDashboardSession()) {
        stopAdminWsReconnect('no authenticated dashboard session');
        return;
      }
      if (adminWs && (adminWs.readyState === WebSocket.OPEN || adminWs.readyState === WebSocket.CONNECTING)) return;
      const proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
      const url = proto + location.host + '/ws/ltp';
      const socket = new WebSocket(url);
      adminWs = socket;

      socket.onopen = function() { console.debug('admin LTP ws open'); if (pollHandle) { clearTimeout(pollHandle); pollHandle = null; } };
      socket.onmessage = function(ev) {
        try {
          const js = JSON.parse(ev.data);
          if (!js) return;

          // ScripCode update
          if (js.scripCode != null && (js.ltp != null || js.last_price != null)) {
            const sc = String(js.scripCode);
            const lv = (js.ltp != null) ? js.ltp : js.last_price;
            ltpCache[sc] = { last_price: lv }; // Cache by scripCode too if needed

            document.querySelectorAll('tr[data-scrip-code="' + sc + '"]').forEach(function(tr) {
                const ltpNum = Number(lv);
                if (Number.isNaN(ltpNum)) return;
                const val = ltpNum.toFixed(2);

                // Update PNL (always uses traded instrument scrip code)
                const pnlTd = tr.querySelector('[data-pnl-key]');
                if (pnlTd) {
                    const status = (tr.getAttribute('data-status') || '').toUpperCase();
                    if (LIVE_PNL_STATUSES.has(status) && pnlTd.dataset.serverPnl!=='true') {
                        const entry = parseFloat(tr.getAttribute('data-entry') || '');
                        const qty = parseFloat(tr.getAttribute('data-qty') || '');
                        if (!Number.isNaN(entry) && !Number.isNaN(qty)) {
                            const pnl = qty * (ltpNum - entry);
                            pnlTd.innerText = Number(pnl).toFixed(2);
                            updatePnlStyle(pnlTd, pnl);
                        }
                    }
                }

                // Update LTP cell (Option LTP)
                const ltpTd = tr.querySelector('td[data-ltp-key]');
                if (ltpTd && ltpTd.dataset.serverPnl!=='true') {
                    ltpTd.innerText = val;
                }
            });
            // Removed return to allow processing of 'i' key if present
          }

          if (js.i && js.last_price != null) { const m = {}; m[js.i] = { last_price: js.last_price }; applyLtpMap(m); return; }
          if (js.data && typeof js.data === 'object') { applyLtpMap(js.data); return; }
          if (Array.isArray(js)) { const m = {}; js.forEach(function(it) { if (it && it.i && it.last_price != null) m[it.i] = { last_price: it.last_price }; }); applyLtpMap(m); return; }

        } catch (e) { console.debug('adminWs parse failed', e); }
      };
      socket.onclose = function() {
        console.debug('admin LTP ws closed');
        if (adminWs === socket) adminWs = null;
        canReconnectAdminWs().then(function(canReconnect) {
          if (canReconnect) scheduleAdminWsReconnect(2000);
        });
      };
      socket.onerror = function(e) { console.debug('admin LTP ws error', e); try { socket.close(); } catch (ign) {} };
    } catch (e) { console.debug('startAdminWs failed', e); scheduleAdminWsReconnect(3000); }
  }

  // --- Helper functions for instrument/strike/expiry/broker/user loading ---
  // (These remain largely same as before, just ensuring they are present)

  // ... (Broker loading, User loading, Place Order form wiring - kept same as previous version but included in full file write) ...

  async function loadUsers() {
    const container = document.getElementById('usersContainer'); if (!container) return; container.innerText = 'Loading users...';
    try {
      if (!window.isAdminSession) {
        const session = window.currentSession || {};
        selectUser(session.id, null, session.customerId, session.username);
        container.innerText = '';
        return;
      }
      let users = null; try { users = await fetchJson('/admin/app-users'); } catch (e) { }
      if (!Array.isArray(users) || users.length === 0) { try { users = await fetchJson('/admin/users'); } catch (e) { } }
      if (!Array.isArray(users)) users = [];
      if (users.length === 0) { container.innerText = 'No users'; return; }
      const ul = document.createElement('ul'); ul.style.padding = '0';
      users.forEach(function(u){
        const li = document.createElement('li'); li.innerText = (u.username || ('user-' + u.id)); li.style.padding = '6px'; li.style.cursor = 'pointer';
        li.addEventListener('click', function(){ selectUser(u.id, li, u.customerId, u.username); });
        ul.appendChild(li);
      });
      container.innerHTML = ''; container.appendChild(ul);
      const first = ul.querySelector('li'); if (first) first.click();
    } catch (e) { container.innerText = 'Error loading users: ' + (e && e.message ? e.message : e); }
  }

  async function loadBrokers(userId) {
    const tbody = document.querySelector('#brokersTable tbody'); if (!tbody) return; tbody.innerHTML = '';
    try {
      const data = await fetchJson(brokerListUrl(userId));
      if (!Array.isArray(data) || data.length === 0) { tbody.innerHTML = '<tr><td colspan="10">No brokers configured</td></tr>'; return; }
      data.forEach(function (b) {
        const tr = document.createElement('tr'); tr.setAttribute('data-broker-id', b.id);
        tr.innerHTML = '<td>' + escapeHtml(b.id || '') + '</td><td>' + escapeHtml(b.brokerName || '') + '</td><td>' + escapeHtml(b.customerId || '') + '</td><td>' + escapeHtml(b.clientCode || '') + '</td><td>' + (b.hasApiKey ? 'Yes' : 'No') + '</td><td>' + booleanLabel(b.active) + '</td><td>' + booleanLabel(b.tradingEnabled) + '</td><td>' + booleanLabel(b.defaultForOrders) + '</td><td><button class="btn" data-action="edit">Edit</button> <button class="btn danger" data-action="delete">Delete</button></td>';
        const feeCell = document.createElement('td');
        const feeForm = document.createElement('form');
        const amount = document.createElement('input'); amount.type = 'number'; amount.min = '0'; amount.max = '10000'; amount.step = '0.01'; amount.required = true;
        amount.value = b.optionsBrokeragePerOrder == null ? '' : b.optionsBrokeragePerOrder; amount.style.width = '85px';
        amount.setAttribute('aria-label', 'Option brokerage per executed order for ' + b.brokerName + ' account ' + b.id);
        const date = document.createElement('input'); date.type = 'date'; date.min = '2026-12-02'; date.required = true;
        date.value = b.optionsBrokerageEffectiveFrom || '2026-12-02'; date.setAttribute('aria-label', 'Brokerage effective date for account ' + b.id);
        const save = document.createElement('button'); save.type = 'submit'; save.className = 'btn'; save.textContent = 'Save brokerage';
        const note = document.createElement('small'); note.textContent = '₹ per executed order. Taxes extra; net P&L is estimated.';
        feeForm.append(amount, date, save, note); feeCell.append(feeForm); tr.insertBefore(feeCell, tr.lastElementChild);
        feeForm.addEventListener('submit', async function(event) {
          event.preventDefault(); save.disabled = true;
          try {
            await ensureCsrf();
            const url = window.isAdminSession ? '/admin/app-users/' + encodeURIComponent(userId) + '/brokers/' + encodeURIComponent(b.id) + '/brokerage'
              : '/api/user/brokers/' + encodeURIComponent(b.id) + '/brokerage';
            await fetchJson(url, {method:'PUT', body:JSON.stringify({perOrder:Number(amount.value), effectiveFrom:date.value})});
            note.textContent = 'Brokerage saved.';
            refreshDayPnlSummary(userId, currentTradeScope(), true).catch(function(){});
          } catch(error) { note.textContent = 'Could not save brokerage: ' + error.message; }
          finally { save.disabled = false; }
        });
        tr.querySelector('[data-action="edit"]').addEventListener('click', function(){ openBrokerEditor(b); });
        tr.querySelector('[data-action="delete"]').addEventListener('click', function(){ deleteBroker(b.id); });
        tbody.appendChild(tr);
      });
    } catch (e) { tbody.innerHTML = '<tr><td colspan="10">Error loading brokers</td></tr>'; }
  }

  function showBrokersSectionFor(userId, userName) {
    const sec = document.getElementById('brokersSection'); const lbl = document.getElementById('selectedUserName');
    if (lbl) lbl.innerText = String(userName != null ? userName : userId);
    if (sec && window.currentUserTab === 'brokers') sec.style.display = 'block';
  }

  function setDisplay(id, value) {
    const el = document.getElementById(id);
    if (el) el.style.display = value;
  }

  function updateTradeSectionTitles() {
    const simulator = currentTradeScope() === 'simulator';
    const requestsTitle = document.getElementById('requestsSectionTitle');
    const analyticsTitle = document.getElementById('analyticsPanelTitle');
    const analyticsPanel = document.getElementById('analyticsPanel');
    const executedTitle = document.getElementById('executedSectionTitle');
    if (requestsTitle) requestsTitle.innerText = simulator ? 'Simulator Requests' : 'Trading Requests';
    if (analyticsTitle) analyticsTitle.innerText = simulator ? 'Simulator Analytics' : 'Analytics';
    if (analyticsPanel) analyticsPanel.dataset.scope = simulator ? 'simulator' : 'own';
    if (executedTitle) executedTitle.innerText = simulator ? 'Simulator Trades Executed' : 'Trades Executed';
  }

  function updateAccountSectionFor(userName) {
    const lbl = document.getElementById('accountUserName');
    if (lbl) lbl.innerText = String(userName || window.selectedUserName || window.selectedUserId || '-');
    const state = document.getElementById('accountPasswordState');
    if (state) state.innerText = '';
    const pw = document.getElementById('accountNewPassword');
    const confirm = document.getElementById('accountConfirmPassword');
    if (pw) pw.value = '';
    if (confirm) confirm.value = '';
    closeAccountConfigEditor();
  }

  function renderUserTabs() {
    const tabs = document.getElementById('userTabs');
    if (!tabs) return;
    const current = window.currentUserTab || 'trading';
    const defs = [
      ['trading', 'Trading'],
      ['analytics', 'Analytics'],
      ['simulator', 'Simulator'],
      ['brokers', 'Brokers'],
      ['account', 'Account']
    ];
    tabs.innerHTML = '';
    defs.forEach(function(def) {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'tab-btn' + (current === def[0] ? ' active' : '');
      btn.setAttribute('data-tab', def[0]);
      btn.innerText = def[1];
      btn.addEventListener('click', function() { showUserTab(def[0]); });
      tabs.appendChild(btn);
    });
  }

  function showUserTab(tab) {
    window.currentUserTab = tab || 'trading';
    renderUserTabs();
    updateTradeSectionTitles();
    const hasUser = !!window.selectedUserId;
    const isSimulator = window.currentUserTab === 'simulator';
    setDisplay('userContent', hasUser ? 'block' : 'none');
    setDisplay('placeOrderPanel', window.currentUserTab === 'trading' ? 'block' : 'none');
    setDisplay('requestsSection', (window.currentUserTab === 'trading' || isSimulator) ? 'block' : 'none');
    setDisplay('executedSection', (window.currentUserTab === 'trading' || isSimulator) ? 'block' : 'none');
    setDisplay('analyticsPanel', (window.currentUserTab === 'analytics' || isSimulator) ? 'block' : 'none');
    setDisplay('brokersSection', window.currentUserTab === 'brokers' ? 'block' : 'none');
    setDisplay('accountSection', window.currentUserTab === 'account' ? 'block' : 'none');
    if ((window.currentUserTab === 'trading' || isSimulator) && window.selectedUserId) {
      loadRequestedOrdersForUser(window.selectedUserId, 0, currentTradeScope()).catch(function(){});
      loadExecutedForUser(window.selectedUserId, getSelectedStatuses(), 0, currentTradeScope()).catch(function(){});
      loadStrategySubscriptions(window.selectedUserId).catch(function(){});
    }
    if (window.currentUserTab === 'analytics' && window.selectedUserId) {
      loadAnalyticsForUser(window.selectedUserId, false, currentAnalyticsScope()).catch(function(){});
    }
    if (isSimulator && window.selectedUserId) {
      loadAnalyticsForUser(window.selectedUserId, false, 'simulator').catch(function(){});
    }
    if (window.currentUserTab === 'brokers' && window.selectedUserId) {
      loadBrokers(window.selectedUserId).catch(function(){});
    }
    if (window.currentUserTab === 'account' && window.selectedUserId) {
      updateAccountSectionFor(window.selectedUserName);
      loadAccountConfigs(window.selectedUserId).catch(function(){});
    }
  }

  function resetAddBrokerForm() { ['b_brokerName','b_customerId','b_apiKey','b_brokerUser','b_brokerPw','b_clientCode','b_totp','b_secret'].forEach(function(id){ const el = document.getElementById(id); if (el) el.value = ''; }); const chk = document.getElementById('b_active'); if (chk) chk.checked = true; const trading = document.getElementById('b_tradingEnabled'); if (trading) trading.checked = false; const def = document.getElementById('b_defaultForOrders'); if (def) def.checked = false; }
  function openAddBrokerForm() { resetAddBrokerForm(); const f = document.getElementById('addBrokerForm'); if (f) f.style.display = 'block'; }
  function closeAddBrokerForm() { const f = document.getElementById('addBrokerForm'); if (f) f.style.display = 'none'; }

  async function openBrokerEditor(b) {
    const editor = document.getElementById('brokerEditor'); if (!editor) return;
    const setVal = (id, val) => { const el = document.getElementById(id); if (el) el.value = (val == null ? '' : val); };
    try {
      document.getElementById('editBrokerIdLbl').innerText = '#' + b.id; editor.setAttribute('data-edit-id', b.id); editor.style.display = 'block'; closeAddBrokerForm();
      const full = await fetchJson(brokerDetailUrl(b.id)).catch(() => null);
      const data = full || b || {};
      setVal('e_brokerName', data.brokerName); setVal('e_customerId', data.customerId); setVal('e_apiKey', data.apiKey); setVal('e_brokerUser', data.brokerUsername); setVal('e_brokerPw', data.brokerPassword); setVal('e_clientCode', data.clientCode); setVal('e_totp', data.totpSecret); setVal('e_secret', data.secretKey);
      const chk = document.getElementById('e_active'); if (chk) chk.checked = !!data.active;
      const trading = document.getElementById('e_tradingEnabled'); if (trading) trading.checked = !!data.tradingEnabled;
      const def = document.getElementById('e_defaultForOrders'); if (def) def.checked = !!data.defaultForOrders;
    } catch (e) { setVal('e_brokerName', b && b.brokerName); setVal('e_customerId', b && b.customerId); const chk = document.getElementById('e_active'); if (chk) chk.checked = !!(b && b.active); const trading = document.getElementById('e_tradingEnabled'); if (trading) trading.checked = !!(b && b.tradingEnabled); const def = document.getElementById('e_defaultForOrders'); if (def) def.checked = !!(b && b.defaultForOrders); }
  }
  function closeBrokerEditor() { const editor = document.getElementById('brokerEditor'); if (editor) { editor.style.display = 'none'; editor.removeAttribute('data-edit-id'); } }

  async function saveEditedBroker() {
    const editor = document.getElementById('brokerEditor'); if (!editor) return;
    const id = editor.getAttribute('data-edit-id'); if (!id) return;
    const getVal = id => { const el = document.getElementById(id); return el ? el.value : null; };
    const toNullIfEmpty = v => (v === '' || v === undefined) ? null : v;
    let customerIdRaw = getVal('e_customerId');
    const body = { brokerName: toNullIfEmpty(getVal('e_brokerName')), customerId: toNullIfEmpty(customerIdRaw), apiKey: toNullIfEmpty(getVal('e_apiKey')), brokerUsername: toNullIfEmpty(getVal('e_brokerUser')), brokerPassword: toNullIfEmpty(getVal('e_brokerPw')), clientCode: toNullIfEmpty(getVal('e_clientCode')), totpSecret: toNullIfEmpty(getVal('e_totp')), secretKey: toNullIfEmpty(getVal('e_secret')), active: (document.getElementById('e_active')||{}).checked, tradingEnabled: (document.getElementById('e_tradingEnabled')||{}).checked, defaultForOrders: (document.getElementById('e_defaultForOrders')||{}).checked };
    if (body.customerId != null) { const n = Number(body.customerId); body.customerId = Number.isNaN(n) ? null : n; }
    try { await ensureCsrf(); await fetchJson(brokerDetailUrl(id), { method: 'PUT', body: JSON.stringify(body) }); closeBrokerEditor(); await loadBrokers(window.selectedUserId); } catch (e) { alert('Failed to save broker: ' + (e && e.message ? e.message : e)); }
  }

  async function deleteBroker(id) { if (!id) return; if (!confirm('Delete broker #' + id + '?')) return; try { await ensureCsrf(); await fetch(brokerDetailUrl(id), { method: 'DELETE', credentials: 'include', headers: { 'X-Requested-With': 'XMLHttpRequest' } }); await loadBrokers(window.selectedUserId); } catch (e) { alert('Failed to delete broker: ' + (e && e.message ? e.message : e)); } }

  async function submitAddBroker() {
    const userId = window.selectedUserId; if (!userId) { alert('Select a user first'); return; }
    const body = { brokerName: (document.getElementById('b_brokerName')||{}).value || null, customerId: (document.getElementById('b_customerId')||{}).value || null, apiKey: (document.getElementById('b_apiKey')||{}).value || null, brokerUsername: (document.getElementById('b_brokerUser')||{}).value || null, brokerPassword: (document.getElementById('b_brokerPw')||{}).value || null, clientCode: (document.getElementById('b_clientCode')||{}).value || null, totpSecret: (document.getElementById('b_totp')||{}).value || null, secretKey: (document.getElementById('b_secret')||{}).value || null, active: (document.getElementById('b_active')||{}).checked, tradingEnabled: (document.getElementById('b_tradingEnabled')||{}).checked, defaultForOrders: (document.getElementById('b_defaultForOrders')||{}).checked };
    if (!body.brokerName) { alert('Broker Name is required'); return; }
    try { await ensureCsrf(); await fetchJson(brokerListUrl(userId), { method: 'POST', body: JSON.stringify(body) }); closeAddBrokerForm(); await loadBrokers(userId); } catch (e) { alert('Failed to add broker: ' + (e && e.message ? e.message : e)); }
  }

  function wireBrokersUI() {
    const btnRefresh = document.getElementById('refreshBrokersBtn'); if (btnRefresh) btnRefresh.addEventListener('click', function(){ if (window.selectedUserId) loadBrokers(window.selectedUserId); });
    const btnShowAdd = document.getElementById('showAddBrokerBtn'); if (btnShowAdd) btnShowAdd.addEventListener('click', function(){ openAddBrokerForm(); });
    const btnAddSubmit = document.getElementById('addBrokerSubmit'); if (btnAddSubmit) btnAddSubmit.addEventListener('click', function(){ submitAddBroker(); });
    const btnAddCancel = document.getElementById('addBrokerCancel'); if (btnAddCancel) btnAddCancel.addEventListener('click', function(){ closeAddBrokerForm(); });
    const btnSaveEdit = document.getElementById('saveBrokerBtn'); if (btnSaveEdit) btnSaveEdit.addEventListener('click', function(){ saveEditedBroker(); });
    const btnCancelEdit = document.getElementById('cancelEditBrokerBtn'); if (btnCancelEdit) btnCancelEdit.addEventListener('click', function(){ closeBrokerEditor(); });
  }

  async function changeAccountPassword() {
    const state = document.getElementById('accountPasswordState');
    const pwEl = document.getElementById('accountNewPassword');
    const confirmEl = document.getElementById('accountConfirmPassword');
    const password = pwEl ? pwEl.value.trim() : '';
    const confirm = confirmEl ? confirmEl.value.trim() : '';
    if (state) state.innerText = '';
    if (!password) { if (state) state.innerText = 'Password is required.'; return; }
    if (password !== confirm) { if (state) state.innerText = 'Passwords do not match.'; return; }
    if (!window.selectedUserId) { if (state) state.innerText = 'No user selected.'; return; }
    const url = window.isAdminSession
      ? '/admin/app-users/' + encodeURIComponent(window.selectedUserId) + '/password'
      : '/api/user/password';
    try {
      await ensureCsrf();
      await fetchJson(url, { method: 'POST', body: JSON.stringify({ password: password }) });
      if (pwEl) pwEl.value = '';
      if (confirmEl) confirmEl.value = '';
      if (state) state.innerText = 'Password updated.';
    } catch (e) {
      if (state) state.innerText = 'Failed to update password: ' + (e && e.message ? e.message : e);
    }
  }

  async function loadAccountConfigs(userId) {
    const tbody = document.querySelector('#accountConfigsTable tbody');
    if (!tbody || !userId) return;
    tbody.innerHTML = '<tr><td colspan="4">Loading configurations...</td></tr>';
    try {
      const configs = await fetchJson(configListUrl(userId));
      if (!Array.isArray(configs) || configs.length === 0) {
        tbody.innerHTML = '<tr><td colspan="4">No configurations created</td></tr>';
        return;
      }
      tbody.innerHTML = '';
      configs.forEach(function(config) {
        const tr = document.createElement('tr');
        tr.innerHTML = '<td>' + escapeHtml(config.keyName) + '</td>' +
          '<td style="word-break:break-word">' + escapeHtml(config.value) + '</td>' +
          '<td>' + booleanLabel(config.enabled) + '</td>' +
          '<td><button class="btn" type="button">Edit</button></td>';
        tr.querySelector('button').addEventListener('click', function() { openAccountConfigEditor(config); });
        tbody.appendChild(tr);
      });
    } catch (e) {
      tbody.innerHTML = '<tr><td colspan="4">Failed to load configurations</td></tr>';
    }
  }

  function openAccountConfigEditor(config) {
    const editor = document.getElementById('accountConfigEditor');
    if (!editor) return;
    const editing = !!(config && config.id != null);
    editor.style.display = 'block';
    if (editing) editor.setAttribute('data-config-id', config.id);
    else editor.removeAttribute('data-config-id');
    const title = document.getElementById('accountConfigEditorTitle');
    const key = document.getElementById('accountConfigKey');
    const value = document.getElementById('accountConfigValue');
    const enabled = document.getElementById('accountConfigEnabled');
    const state = document.getElementById('accountConfigState');
    if (title) title.innerText = editing ? 'Edit Configuration' : 'Add Configuration';
    if (key) key.value = editing ? (config.keyName || '') : '';
    if (value) value.value = editing && config.value != null ? String(config.value) : '';
    if (enabled) enabled.checked = editing ? !!config.enabled : true;
    if (state) state.innerText = '';
    if (key) key.focus();
  }

  function closeAccountConfigEditor() {
    const editor = document.getElementById('accountConfigEditor');
    if (!editor) return;
    editor.style.display = 'none';
    editor.removeAttribute('data-config-id');
    const state = document.getElementById('accountConfigState');
    if (state) state.innerText = '';
  }

  async function saveAccountConfig() {
    const editor = document.getElementById('accountConfigEditor');
    const state = document.getElementById('accountConfigState');
    const userId = window.selectedUserId;
    if (!editor || !userId) return;
    const configId = editor.getAttribute('data-config-id');
    const keyEl = document.getElementById('accountConfigKey');
    const valueEl = document.getElementById('accountConfigValue');
    const enabledEl = document.getElementById('accountConfigEnabled');
    const keyName = keyEl ? keyEl.value.trim() : '';
    if (!keyName) { if (state) state.innerText = 'Configuration key is required.'; return; }
    const body = {
      keyName: keyName,
      value: valueEl ? valueEl.value : '',
      enabled: !!(enabledEl && enabledEl.checked)
    };
    const url = configId ? configDetailUrl(userId, configId) : configListUrl(userId);
    try {
      await ensureCsrf();
      await fetchJson(url, { method: configId ? 'PUT' : 'POST', body: JSON.stringify(body) });
      closeAccountConfigEditor();
      await loadAccountConfigs(userId);
    } catch (e) {
      if (state) state.innerText = 'Failed to save configuration: ' + (e && e.message ? e.message : e);
    }
  }

  function wireAccountUI() {
    const btn = document.getElementById('changeAccountPasswordBtn');
    if (btn) btn.addEventListener('click', changeAccountPassword);
    const addConfig = document.getElementById('addAccountConfigBtn');
    if (addConfig) addConfig.addEventListener('click', function() { openAccountConfigEditor(null); });
    const saveConfig = document.getElementById('saveAccountConfigBtn');
    if (saveConfig) saveConfig.addEventListener('click', saveAccountConfig);
    const cancelConfig = document.getElementById('cancelAccountConfigBtn');
    if (cancelConfig) cancelConfig.addEventListener('click', closeAccountConfigEditor);
  }

  function selectUser(appUserId, liElem, customerId, username) {
    window.selectedUserId = appUserId; window.selectedCustomerId = (customerId == null || customerId === 'null' || customerId === '') ? appUserId : customerId; window.selectedUserName = username || (typeof window.selectedCustomerId !== 'undefined' ? String(window.selectedCustomerId) : String(appUserId));
    const lbl = document.getElementById('placeOrderSelectedUser'); if (lbl) lbl.innerText = window.selectedUserName;
    if (!window.currentUserTab) window.currentUserTab = 'trading';
    const parent = document.getElementById('usersContainer'); if (parent) parent.querySelectorAll('li').forEach(function(li){ li.classList && li.classList.remove('active'); }); if (liElem && liElem.classList) liElem.classList.add('active');
    loadStrategyBrokers(appUserId);
    showBrokersSectionFor(appUserId, window.selectedUserName);
    updateAccountSectionFor(window.selectedUserName);
    showUserTab(window.currentUserTab);
  }

  function wireAdminForm() {
    const exSel = document.getElementById('exchange'); const instrSel = document.getElementById('instrument'); const strikeSel = document.getElementById('strikePrice'); const expirySel = document.getElementById('expiry'); const optionTypeSel = document.getElementById('optionType');
    if (!exSel) return;
    let strikeLoad = 0, expiryLoad = 0;
    exSel.addEventListener('change', async function () {
      const ex = (this.value || '').trim();
      strikeLoad++; expiryLoad++;
      if (!instrSel) return; instrSel.disabled = true; instrSel.innerHTML = '<option value="">Loading...</option>';
      const isNCBC = (ex === 'NC' || ex === 'BC');
      if (strikeSel) { strikeSel.disabled = !!isNCBC; strikeSel.innerHTML = '<option value="">Select Strike</option>'; }
      if (expirySel) { expirySel.disabled = !!isNCBC; expirySel.innerHTML = '<option value="">Select Expiry</option>'; }
      if (optionTypeSel) { optionTypeSel.disabled = !!isNCBC; if (isNCBC) optionTypeSel.value = ''; }
      if (!ex) { instrSel.innerHTML = '<option value="">Select Instrument</option>'; instrSel.disabled = true; return; }
      try { const instruments = await fetchInstrumentsForExchange(ex); populateInstruments(instruments); instrSel.disabled = false; } catch (e) { instrSel.innerHTML = '<option value="">Select Instrument</option>'; instrSel.disabled = true; }
    });
    try {
        const cell = document.getElementById('instrumentCell');
        if (cell) {
          let btn = document.getElementById('reloadInstrumentsBtn');
          if (!btn) { btn = document.createElement('button'); btn.id = 'reloadInstrumentsBtn'; btn.className = 'btn'; btn.type = 'button'; btn.textContent = 'Reload'; try { cell.appendChild(btn); } catch (e) {} }
          if (btn && !btn.__wired) { btn.__wired = true; btn.addEventListener('click', async function () { await reloadInstrumentsForCurrentExchange(); }); }
        }
    } catch (e) {}
    if (instrSel) {
      instrSel.addEventListener('change', async function () {
        const instrument = (this.value || '').trim(); const ex = (exSel.value || '').trim();
        const request = ++strikeLoad; expiryLoad++;
        if (strikeSel) strikeSel.innerHTML = '<option value="">Select Strike</option>'; if (expirySel) expirySel.innerHTML = '<option value="">Select Expiry</option>';
        if (!instrument) return;
        const isNCBC = (ex === 'NC' || ex === 'BC');
        if (isNCBC) {
            const underlyingExchangeMap = { 'NF': 'NSE', 'BF': 'BSE', 'NC': 'NSE', 'BC': 'BSE' }; const mappedExchange = underlyingExchangeMap[ex] || ex;
            fetchMStockLtp({ exchange: mappedExchange, instrument }).then(ltp => { if (ltp != null) document.getElementById('entryPrice').value = ltp; }).catch(() => {});
            return;
        }
        try { const strikes = await fetchStrikes(ex, instrument); if (request !== strikeLoad) return; if (Array.isArray(strikes) && strikeSel) { strikeSel.innerHTML = '<option value="">Select Strike</option>' + strikes.map(s => '<option value="' + escapeHtml(s) + '">' + escapeHtml(s) + '</option>').join(''); strikeSel.disabled = false; fetchUnderlyingAndSelectNearestStrike(ex, instrument, strikes); } } catch (e) { }
      });
    }
    if (strikeSel) strikeSel.addEventListener('change', async function () {
      const request = ++expiryLoad, previous = expirySel ? expirySel.value : '';
      const strike = this.value, instrument = instrSel ? instrSel.value : '', ex = exSel.value;
      if (expirySel) expirySel.innerHTML = '<option value="">Select Expiry</option>';
      if (!strike) return;
      const expiries = await fetchExpiries(ex, instrument, strike);
      if (request !== expiryLoad) return;
      if (Array.isArray(expiries) && expirySel) {
        expirySel.innerHTML = '<option value="">Select Expiry</option>' + expiries.map(s => '<option value="' + escapeHtml(s) + '">' + escapeHtml(s) + '</option>').join('');
        expirySel.disabled = false;
        if (expiries.includes(previous)) expirySel.value = previous;
        fetchOptionLtpAndPopulateEntry();
      }
    });
    if (expirySel) expirySel.addEventListener('change', function () { fetchOptionLtpAndPopulateEntry(); });
    if (optionTypeSel) optionTypeSel.addEventListener('change', function () { fetchOptionLtpAndPopulateEntry(); });
  }

  async function reloadInstrumentsForCurrentExchange() {
    const exSel = document.getElementById('exchange');
    const instrSel = document.getElementById('instrument');
    const ex = exSel ? (exSel.value || '').trim() : '';
    if (!ex) {
      return;
    }
    if (instrSel) {
      instrSel.disabled = true;
      instrSel.innerHTML = '<option value="">Loading...</option>';
    }
    const instruments = await fetchInstrumentsForExchange(ex);
    populateInstruments(instruments || []);
    if (instrSel) {
      instrSel.disabled = false;
    }
  }

  // --- Place Order wiring ---
  let strategyBrokerLoadSeq=0;
  async function loadStrategyBrokers(userId) {
    const select=document.getElementById('strategyBroker'); if(!select)return;
    const sequence=++strategyBrokerLoadSeq;
    const previous=select.dataset.userId===String(userId) ? select.value : '';
    select.dataset.userId=String(userId || '');select.disabled=true;
    select.replaceChildren(new Option(userId ? 'Loading broker accounts...' : 'Select a user first',''));
    if(!userId)return;
    try {
      const configuredBrokers=await fetchJson(brokerListUrl(userId));
      const btst = document.getElementById('strategyTemplate')?.value === 'FNO_BTST_ATM_CE';
      const brokers = btst ? configuredBrokers.filter(b => ['SIMULATOR','SHAREKHAN','MSTOCK','DHAN'].includes(String(b.brokerName).toUpperCase()) && b.active) : configuredBrokers;
      if(sequence!==strategyBrokerLoadSeq || String(window.selectedUserId)!==String(userId))return;
      select.replaceChildren(new Option(brokers.length ? 'Choose a broker account' : 'No broker accounts configured',''));
      brokers.forEach(b=>select.append(new Option((b.brokerName || 'Broker')+' · '+(b.clientCode || 'Account '+b.id)+(b.tradingEnabled ? '' : ' (trading disabled)'),String(b.id))));
      select.value=brokers.some(b=>String(b.id)===previous) ? previous : brokers.length===1 ? String(brokers[0].id) : '';
      select.disabled=!brokers.length;
    } catch(error) {
      if(sequence===strategyBrokerLoadSeq)select.replaceChildren(new Option('Unable to load brokers; refresh strategies to retry',''));
    }
  }

  async function resolveBrokerForUser(userId) {
    try {
      const list = await fetchJson(brokerListUrl(userId)).catch(() => null);
      if (!Array.isArray(list) || list.length === 0) return null;
      const defaultBroker = list.find(b => b && b.active && b.defaultForOrders); if (defaultBroker) return defaultBroker.id;
      const tradingBroker = list.find(b => b && b.active && b.tradingEnabled); if (tradingBroker) return tradingBroker.id;
      const activeSk = list.find(b => b && b.brokerName && String(b.brokerName).toLowerCase() === 'sharekhan' && b.active); if (activeSk) return activeSk.id;
      const activeAny = list.find(b => b && b.active); if (activeAny) return activeAny.id;
      const anySk = list.find(b => b && b.brokerName && String(b.brokerName).toLowerCase() === 'sharekhan'); if (anySk) return anySk.id;
      return list[0].id || null;
    } catch (e) { return null; }
  }

  function wirePlaceOrderForm() {
    const form = document.getElementById('adminPlaceOrderForm'); const resultDiv = document.getElementById('result'); const errDiv = document.getElementById('serverError'); const btn = document.getElementById('adminPlaceOrderBtn'); const resetBtn = document.getElementById('adminPlaceOrderReset');
    const triggerAllBtn = document.getElementById('triggerForAllUsersBtn');
    if (!form) return;
    function readVal(id) { const el = document.getElementById(id); return el ? el.value : null; }
    function readNum(id) { const v = readVal(id); if (v == null || v === '') return null; const n = Number(v); return (Number.isNaN(n) ? null : n); }
    async function buildPayload(userIdOverride) {
      const ex = readVal('exchange'); const instrument = readVal('instrument'); const strikeStr = readVal('strikePrice'); const expiry = readVal('expiry'); const optionType = readVal('optionType'); const isNCBC = (ex === 'NC' || ex === 'BC');
      const payload = { exchange: ex || null, instrument: instrument || null, strikePrice: isNCBC ? null : (strikeStr ? Number(strikeStr) : null), expiry: isNCBC ? null : (expiry || null), optionType: isNCBC ? null : (optionType || null), entryPrice: readNum('entryPrice'), stopLoss: readNum('stopLoss'), target1: readNum('target1'), target2: readNum('target2'), target3: readNum('target3'), quantity: readNum('quantity'), intraday: !!(document.getElementById('intraday') && document.getElementById('intraday').checked), tslEnabled: !!(document.getElementById('tslEnabled') && document.getElementById('tslEnabled').checked), useSpotPrice: !!(document.getElementById('useSpotPrice') && document.getElementById('useSpotPrice').checked), useSpotForEntry: !!(document.getElementById('useSpotForEntry') && document.getElementById('useSpotForEntry').checked), useSpotForSl: !!(document.getElementById('useSpotForSl') && document.getElementById('useSpotForSl').checked), useSpotForTarget: !!(document.getElementById('useSpotForTarget') && document.getElementById('useSpotForTarget').checked), spotScripCode: readNum('spotScripCode'), trailingSl: null, userId: userIdOverride || window.selectedUserId || null, brokerCredentialsId: null, source: window.isAdminSession ? 'admin-ui' : 'user-ui' };
      if (payload.userId) payload.brokerCredentialsId = await resolveBrokerForUser(payload.userId);
      return payload;
    }

    if (triggerAllBtn) {
        triggerAllBtn.addEventListener('click', async function(e) {
            e.preventDefault();
            if (errDiv) { errDiv.style.display = 'none'; errDiv.innerText = ''; } if (resultDiv) { resultDiv.innerText = ''; }
            try {
                if (triggerAllBtn) triggerAllBtn.disabled = true; await ensureCsrf(); const body = await buildPayload(null);
                if (!body.exchange) throw new Error('Exchange is required'); if (!body.instrument) throw new Error('Instrument is required'); if (body.entryPrice == null) throw new Error('Entry Price is required'); if (body.stopLoss == null) throw new Error('Stop Loss is required');
                const resp = await fetchJson('/admin/trigger-all', { method: 'POST', body: JSON.stringify(body) });
                if (resultDiv) resultDiv.innerText = 'Triggered for all users successfully.';
            } catch (err) { const msg = (err && err.message) ? err.message : String(err); if (errDiv) { errDiv.style.display = 'block'; errDiv.innerText = msg; } else alert('Trigger All failed: ' + msg); } finally { if (triggerAllBtn) triggerAllBtn.disabled = false; }
        });
    }

    form.addEventListener('submit', async function (e) {
      e.preventDefault(); if (errDiv) { errDiv.style.display = 'none'; errDiv.innerText = ''; } if (resultDiv) { resultDiv.innerText = ''; }
      try {
        if (btn) btn.disabled = true; await ensureCsrf(); const body = await buildPayload(window.selectedUserId);
        if (!body.exchange) throw new Error('Exchange is required'); if (!body.instrument) throw new Error('Instrument is required'); if (body.entryPrice == null) throw new Error('Entry Price is required'); if (body.stopLoss == null) throw new Error('Stop Loss is required');
        const alreadyExecuted = document.getElementById('alreadyExecuted') && document.getElementById('alreadyExecuted').checked;
        const url = alreadyExecuted ? '/api/trades/manual-execute' : '/api/trades/trigger-on-price';
        const resp = await fetchJson(url, { method: 'POST', body: JSON.stringify(body) });
        if (alreadyExecuted) { if (resultDiv) resultDiv.innerText = 'Executed trade added: ' + (resp && resp.id ? ('Trade #' + resp.id) : 'OK'); } else { if (resultDiv) resultDiv.innerText = 'Order placed: ' + (resp && resp.id ? ('Request #' + resp.id) : 'OK'); }
        if (window.selectedUserId) { await loadRequestedOrdersForUser(window.selectedUserId); await loadExecutedForUser(window.selectedUserId, getSelectedStatuses()); await loadAnalyticsForUser(window.selectedUserId); }
      } catch (err) { const msg = (err && err.message) ? err.message : String(err); if (errDiv) { errDiv.style.display = 'block'; errDiv.innerText = msg; } else alert('Place Order failed: ' + msg); } finally { if (btn) btn.disabled = false; }
    });
    if (resetBtn) {
      resetBtn.addEventListener('click', function () {
        ['exchange','instrument','strikePrice','expiry','entryPrice','stopLoss','target1','target2','target3','spotScripCode'].forEach(function(id){ const el = document.getElementById(id); if (el) { if (el.tagName === 'SELECT') el.selectedIndex = 0; else el.value=''; } });
        const opt = document.getElementById('optionType'); if (opt) { opt.value = 'CE'; if (opt.value !== 'CE' && opt.options.length > 0) opt.selectedIndex = 0; }
        const qty = document.getElementById('quantity'); if (qty) qty.value = '1';
        const intr = document.getElementById('intraday'); if (intr) intr.checked = false; const ae = document.getElementById('alreadyExecuted'); if (ae) ae.checked = false; const tsl = document.getElementById('tslEnabled'); if (tsl) tsl.checked = false; const usp = document.getElementById('useSpotPrice'); if (usp) usp.checked = false; const use = document.getElementById('useSpotForEntry'); if (use) use.checked = false; const uss = document.getElementById('useSpotForSl'); if (uss) uss.checked = false; const ust = document.getElementById('useSpotForTarget'); if (ust) ust.checked = false;
        if (resultDiv) resultDiv.innerText = ''; if (errDiv) { errDiv.style.display = 'none'; errDiv.innerText = ''; }
      });
    }
  }

  async function loadStrategyTemplates() {
    const select = document.getElementById('strategyTemplate');
    if (!select) return;
    try {
      const templates = await fetchJson('/api/strategies/templates');
      if (!Array.isArray(templates) || templates.length === 0) {
        select.innerHTML = '<option value="">No strategies</option>';
        return;
      }
      select.innerHTML = templates.map(t => '<option value="' + escapeHtml(t.id) + '">' + escapeHtml(t.name || t.id) + '</option>').join('');
    } catch (e) {
      select.innerHTML = '<option value="">Strategies unavailable</option>';
      console.debug('Failed to load strategy templates', e);
    }
  }

  async function refreshScriptMaster(kind) {
    const result = document.getElementById('scriptMasterResult');
    const mstockBtn = document.getElementById('refreshMStockMasterBtn');
    const sharekhanBtn = document.getElementById('refreshSharekhanMasterBtn');
    const errDiv = document.getElementById('serverError');
    const isMStock = kind === 'mstock';
    const btn = isMStock ? mstockBtn : sharekhanBtn;
    if (result) result.innerText = (isMStock ? 'mStock' : 'Sharekhan') + ' refresh started...';
    if (errDiv) { errDiv.style.display = 'none'; errDiv.innerText = ''; }
    if (mstockBtn) mstockBtn.disabled = true;
    if (sharekhanBtn) sharekhanBtn.disabled = true;
    try {
      await ensureCsrf();
      const url = isMStock ? '/api/mstock/instruments/refresh' : '/api/scripts/refresh';
      const resp = await fetchJson(url, { method: 'POST' });
      const rows = resp && resp.rows != null ? ' Rows: ' + resp.rows + '.' : '';
      if (result) result.innerText = (resp && resp.message ? resp.message : 'Refresh completed.') + rows;
      await reloadInstrumentsForCurrentExchange().catch(function(){});
    } catch (e) {
      const msg = e && e.message ? e.message : String(e);
      if (result) result.innerText = 'Refresh failed.';
      if (errDiv) { errDiv.style.display = 'block'; errDiv.innerText = msg; } else alert(msg);
    } finally {
      if (mstockBtn) mstockBtn.disabled = false;
      if (sharekhanBtn) sharekhanBtn.disabled = false;
      if (btn) btn.focus();
    }
  }

  function wireScriptMasterPanel() {
    const mstockBtn = document.getElementById('refreshMStockMasterBtn');
    const sharekhanBtn = document.getElementById('refreshSharekhanMasterBtn');
    if (mstockBtn) {
      mstockBtn.addEventListener('click', function () {
        refreshScriptMaster('mstock');
      });
    }
    if (sharekhanBtn) {
      sharekhanBtn.addEventListener('click', function () {
        refreshScriptMaster('sharekhan');
      });
    }
  }

  function wireStrategyPanel() {
    window.StrategyRunView?.riskForm(document.getElementById('adminRunRisk'));
    const btn = document.getElementById('applyStrategyBtn');
    const refreshBtn = document.getElementById('refreshStrategiesBtn');
    const result = document.getElementById('strategyResult');
    const errDiv = document.getElementById('serverError');
    const statusFilter=document.getElementById('strategyStatusFilter');
    if(statusFilter)statusFilter.addEventListener('change',()=>loadStrategySubscriptions(window.selectedUserId));
    const templateSelect = document.getElementById('strategyTemplate');
    const symbolInput = document.getElementById('strategySymbol');
    const instrumentPicker=window.StrategyInstrumentPicker.mount(document.getElementById('strategyInstrumentPicker'),symbolInput,async url=>{
      const response=await fetch(url);if(!response.ok)throw new Error('Unable to load symbols');return response.json();
    });
    const quantitiesInput = document.getElementById('strategySymbolQuantities');
    const quantitiesRow = document.getElementById('strategySymbolQuantitiesRow');
    const isSpotBigTradePlus = function () {
      return ['SPOT_ATR_PDH_BIGTRADEPLUS', 'SPOT_ATR_PDL_BIGTRADEPLUS'].includes(String((templateSelect && templateSelect.value) || '').trim().toUpperCase());
    };
    const isStockMover = function () {
      return String((templateSelect && templateSelect.value) || '').toUpperCase() === 'STOCK_0925_MOVER_ATR_BREAKOUT';
    };
    const automaticUniverseTemplate = function () {
      const id = (templateSelect && templateSelect.value ? templateSelect.value : '').trim().toUpperCase();
      return id === 'STOCK_0925_MOVER_ATR_BREAKOUT' || id === 'FNO_0925_MOVER_ATR_BREAKOUT' || id === 'MARKETAUX_SENTIMENT_SWING_ATR' || id === 'FNO_BTST_ATM_CE';
    };
    const updateSymbolInput = function () {
      if (!symbolInput) return;
      const timedStraddle = String((templateSelect && templateSelect.value) || '') === 'EXPIRY_LONG_STRADDLE';
      const naturalGas = ['MCX_NATURALGAS_ATM_BREAKOUT','MCX_NATURALGAS_SCALPING','MCX_NATURALGAS_TREND_AVERAGING'].includes(String((templateSelect && templateSelect.value) || ''));
      const adxDmi = String((templateSelect && templateSelect.value) || '') === 'ADX_DMI_FIXED_PARTIALS';
      const niftyThree = String((templateSelect && templateSelect.value) || '') === 'NIFTY_THREE_CANDLE_ATM';
      const profitRow = document.getElementById('strategyProfitTargetRow');
      const profitInput = document.getElementById('strategyProfitTargetPerLot');
      if (profitRow) profitRow.style.display = 'none';
      if (profitInput) {profitInput.disabled = true;profitInput.value='';}
      window.StrategyRunView?.resetRisk(document.getElementById('adminRunRisk'));
      const mode=document.querySelector('#adminRunRisk [data-risk-field=amountMode]');if(mode)mode.value=timedStraddle?'PER_LOT':'TOTAL';
      const btst = templateSelect?.value === 'FNO_BTST_ATM_CE';
      const sameDayInput = document.getElementById('strategyIntraday');
      if (sameDayInput) {
        sameDayInput.disabled = timedStraddle || naturalGas || niftyThree || adxDmi || btst;
        if (sameDayInput.disabled) sameDayInput.checked = !btst;
      }
      const automatic = automaticUniverseTemplate();
      const btp = isSpotBigTradePlus();
      symbolInput.disabled = automatic;
      symbolInput.readOnly = naturalGas;
      symbolInput.style.display = btp ? 'none' : '';
      if (quantitiesRow) quantitiesRow.style.display = btp ? '' : 'none';
      const lotsInput = document.getElementById('strategyLots');
      const averaging = String((templateSelect && templateSelect.value) || '') === 'MCX_NATURALGAS_TREND_AVERAGING';
      if (lotsInput) {
        lotsInput.readOnly=averaging;
        if(averaging){lotsInput.value='4';lotsInput.dataset.averagingDefault='true';}
        else if(lotsInput.dataset.averagingDefault){lotsInput.value='1';delete lotsInput.dataset.averagingDefault;}
      }
      window.StrategyRunView.averagingHelp(document.getElementById('adminRunRisk'),averaging);
      window.StrategyRunView.niftyThreeHelp(document.getElementById('adminRunRisk'),niftyThree);
      document.querySelectorAll('#adminRunRisk [data-risk-field]').forEach(field=>{field.readOnly=averaging || niftyThree || adxDmi || btst;if(field.tagName==='SELECT')field.disabled=averaging || niftyThree || adxDmi || btst;});
      if(averaging){
        document.querySelector('#adminRunRisk [data-risk-field=maxLoss]').value='3000';
        document.querySelector('#adminRunRisk [data-risk-field=profitTarget]').value='1250';
      }
      if(adxDmi && lotsInput)lotsInput.value='3';
      if(niftyThree){symbolInput.value='NIFTY';if(lotsInput)lotsInput.value='1';document.querySelector('#adminRunRisk [data-risk-field=maxLoss]').value='3000';if(mode)mode.value='PER_LOT';}
      const investmentRow = document.getElementById('strategyInvestmentRow');
      if (investmentRow) investmentRow.style.display = isStockMover() ? '' : 'none';
      if (lotsInput && (btp || isStockMover())) lotsInput.closest('.form-row').style.display = 'none';
      else if (lotsInput) lotsInput.closest('.form-row').style.display = '';
      symbolInput.value = naturalGas ? 'NATURALGAS' : automatic ? '' : String((templateSelect && templateSelect.value) || '') === 'EXPIRY_LONG_STRADDLE' && !symbolInput.value.trim() ? 'NIFTY' : symbolInput.value;
      instrumentPicker.configure({enabled:niftyThree,exchange:'NC',symbol:niftyThree?'NIFTY':''});
      symbolInput.placeholder = automatic
        ? 'Selected automatically from the F&O stock universe'
        : 'e.g. NIFTY, RELIANCE; use commas/new lines for manual F&O lists';
    };
    if (templateSelect) {
      templateSelect.addEventListener('change', () => {
        updateSymbolInput();
        loadStrategyBrokers(window.selectedUserId);
      });
      updateSymbolInput();
    }
    if (refreshBtn) {
      refreshBtn.addEventListener('click', function () {
        loadStrategyBrokers(window.selectedUserId);
        loadStrategySubscriptions(window.selectedUserId).catch(function(){});
      });
    }
    if (!btn) return;
    btn.addEventListener('click', async function () {
      if (result) result.innerText = '';
      if (errDiv) { errDiv.style.display = 'none'; errDiv.innerText = ''; }
      const selectedStrategyUserId=window.selectedUserId || null;
      const templateId = (document.getElementById('strategyTemplate') || {}).value || '';
      const symbol = ((document.getElementById('strategySymbol') || {}).value || '').trim().toUpperCase();
      const automaticUniverse = automaticUniverseTemplate();
      const lotsValue = Number((document.getElementById('strategyLots') || {}).value || '1');
      const intraday = !!(document.getElementById('strategyIntraday') && document.getElementById('strategyIntraday').checked);
      if (!templateId) { if (result) result.innerText = 'Select a strategy template.'; return; }
      const btp = isSpotBigTradePlus();
      const profitText = String((document.getElementById('strategyProfitTargetPerLot') || {}).value || '').trim();
      const profitTargetPerLot = templateId === 'EXPIRY_LONG_STRADDLE' && profitText && Number(profitText) > 0 ? Number(profitText) : null;
      if (templateId === 'EXPIRY_LONG_STRADDLE' && profitText && (!/^\d+(\.\d{1,2})?$/.test(profitText) || Number(profitText) > 999999999.99)) {
        if (result) result.innerText = 'Enter a nonnegative profit target with up to two decimal places.';
        return;
      }
      const stockMover = isStockMover();
      const investmentText = String((document.getElementById('strategyInvestmentPerStock') || {}).value || '').trim();
      const investmentPerStock = Number(investmentText);
      let riskSettings;
      try {riskSettings=window.StrategyRunView?.readRisk(document.getElementById('adminRunRisk')) || null;} catch(error) {if(result)result.innerText=error.message;return;}
      if (['MCX_NATURALGAS_ATM_BREAKOUT','MCX_NATURALGAS_SCALPING','MCX_NATURALGAS_TREND_AVERAGING'].includes(templateId) && !riskSettings?.maxLoss) {if(result)result.innerText='Set a maximum rupee loss for Natural Gas.';return;}
      if (stockMover && (!/^\d+(\.\d{1,2})?$/.test(investmentText) || !Number.isFinite(investmentPerStock) || investmentPerStock <= 0 || investmentPerStock > 999999999.99)) {
        if (result) result.innerText = 'Enter a positive investment per stock with up to two decimal places.';
        return;
      }
      const rows = btp ? String((quantitiesInput || {}).value || '').split(/[\n,;]+/).map(v => v.trim()).filter(Boolean) : [];
      if (btp && rows.length === 0) { if (result) result.innerText = 'Enter at least one SYMBOL:QUANTITY row.'; return; }
      if (!btp && !automaticUniverse && !symbol) { if (result) result.innerText = 'Enter a symbol.'; return; }
      try {
        btn.disabled = true;
        await ensureCsrf();
        if(String(window.selectedUserId)!==String(selectedStrategyUserId))throw new Error('Selected user changed. Review the strategy before starting.');
        const brokerSelect=document.getElementById('strategyBroker');
        if(!brokerSelect || brokerSelect.disabled || brokerSelect.dataset.userId!==String(window.selectedUserId) || !brokerSelect.value)
          throw new Error('Choose a broker account for this strategy.');
        const brokerCredentialsId=Number(brokerSelect.value);
        const configurations = btp ? rows.map(row => {
          const parts = row.split(':').map(v => v.trim());
          const quantity = Number(parts[1]);
          if (parts.length !== 2 || !parts[0] || !Number.isInteger(quantity) || quantity < 3) throw new Error('Use SYMBOL:QUANTITY, with quantity at least 3. Invalid row: ' + row);
          return { symbol: parts[0].toUpperCase(), lots: quantity };
        }) : [{ symbol: automaticUniverse ? 'FNO_UNIVERSE' : symbol, lots: Number.isFinite(lotsValue) && lotsValue > 0 ? lotsValue : 1 }];
        const responses = [];
        for (const configuration of configurations) {
          responses.push(await fetchJson('/api/strategies/start', { method: 'POST', body: JSON.stringify({
            templateId, symbol: configuration.symbol, ...(templateId==='NIFTY_THREE_CANDLE_ATM'?instrumentPicker.selection():{}), lots: stockMover ? null : configuration.lots,
            investmentPerStock: stockMover ? investmentPerStock : null, profitTargetPerLot, riskSettings, intraday,
            userId: selectedStrategyUserId, brokerCredentialsId, source: 'strategy:' + templateId
          }) }));
        }
        if (result) result.innerText = 'STARTED: ' + responses.length + ' strategy subscription(s) are running in background.';
        await loadStrategySubscriptions(window.selectedUserId);
      } catch (e) {
        const msg = e && e.message ? e.message : String(e);
        if (errDiv) { errDiv.style.display = 'block'; errDiv.innerText = msg; } else alert(msg);
      } finally {
        btn.disabled = false;
      }
    });
  }

  let strategySubscriptionLoadSeq=0;
  async function loadStrategySubscriptions(userId) {
    const sequence=++strategySubscriptionLoadSeq;
    const tbody = document.querySelector('#strategy-subscriptions-table tbody');
    if (!tbody) return;
    const uid = userId || window.selectedUserId || null;
    if (!uid && !window.isAdminSession) {
      tbody.innerHTML = '<tr><td colspan="9">No user selected</td></tr>';
      return;
    }
    try {
      const filter=(document.getElementById('strategyStatusFilter') || {}).value || 'ACTIVE';
      const url = '/api/strategies/subscriptions?status='+encodeURIComponent(filter)+(uid ? ('&userId=' + encodeURIComponent(uid)) : '');
      const rows = await fetchJson(url);
      if(sequence!==strategySubscriptionLoadSeq)return;
      if (!Array.isArray(rows) || rows.length === 0) {
        tbody.innerHTML = '<tr><td colspan="9">No strategies</td></tr>';
        return;
      }
      tbody.innerHTML = '';
      rows.forEach(row => {
        const tr = document.createElement('tr');
        tr.innerHTML = '<td>' + escapeHtml(row.id) + '</td>' +
          '<td>' + escapeHtml(row.templateId || '-') + '<br><small>Broker #' + escapeHtml(row.brokerCredentialsId || '-') + '</small></td>' +
          '<td>' + escapeHtml((row.exchange ? row.exchange+' · ' : '')+(row.symbol || '-')) + '</td>' +
          '<td>' + escapeHtml(row.investmentPerStock != null ? '₹' + row.investmentPerStock + ' / stock' : (row.lots != null ? row.lots : '-') + (row.profitTargetPerLot ? ' lots · profit target ₹' + row.profitTargetPerLot + ' / lot / session (₹' + (row.profitTargetPerLot * row.lots).toFixed(2) + ' total)' : '')) + '</td>' +
          '<td>' + escapeHtml(row.status || '-') + '</td>' +
          '<td>' + escapeHtml(row.lastEvaluatedAt || '-') + '</td>' +
          '<td>' + escapeHtml(row.lastMessage || '-') + '</td>' +
          '<td>' + escapeHtml(row.generatedTradeRequestId || '-') + '</td>';
        const action = document.createElement('td');
        if (['ACTIVE','TRIGGERED','PAUSED'].includes(String(row.status || '').toUpperCase())) {
          const paused = row.status === 'PAUSED';
          const toggle = document.createElement('button');
          toggle.className = 'btn small';
          toggle.innerText = paused ? 'Resume' : 'Pause';
          toggle.addEventListener('click', async function () {
            if (!confirm(paused ? 'Resume scheduled evaluations with saved settings? Daily entry limits still apply.' : 'Pause future evaluations? Existing orders and positions continue to be managed. An entry already being submitted may still complete.')) return;
            toggle.disabled = true;
            try {
              await ensureCsrf();
              await fetchJson('/api/strategies/subscriptions/' + encodeURIComponent(row.id) + (paused ? '/resume' : '/pause'), { method: 'POST' });
              document.getElementById('strategyStatusFilter').value = 'ALL';
              await loadStrategySubscriptions(uid);
            } catch (error) { alert(error.message || 'Unable to update strategy. Refresh and try again.'); }
            finally { toggle.disabled = false; }
          });
          action.appendChild(toggle);
          if(row.templateId==='NIFTY_THREE_CANDLE_ATM' && !paused){
            const resize=document.createElement('button');resize.className='btn small';resize.textContent='Change lots';
            resize.addEventListener('click',async()=>{
              resize.disabled=true;
              try {
                const changed=await window.StrategyRunView.resizeNifty(row,async(url,method,body)=>{
                  await ensureCsrf();return fetchJson(url,{method,body:JSON.stringify(body)});
                });
                if(changed)await loadStrategySubscriptions(uid);
              }catch(error){alert(error.message || 'Unable to change lots.');}
              finally{resize.disabled=false;}
            });
            action.appendChild(resize);
          }
          const manualFno = ['FNO_VWAP_RECLAIM_BASE_CE', 'FNO_VWAP_RECLAIM_BASE_PE', 'FNO_ATR_PREVIOUS_DAY_CE', 'FNO_ATR_PREVIOUS_DAY_PE'].includes(String(row.templateId || '').toUpperCase());
          if (manualFno) {
            const update = document.createElement('button');
            update.className = 'btn small';
            update.innerText = 'Update symbols';
            update.addEventListener('click', async function () {
              const symbols = prompt('Comma-separated F&O symbols:', row.symbol || '');
              if (symbols === null) return;
              await ensureCsrf();
              await fetchJson('/api/strategies/subscriptions/' + encodeURIComponent(row.id) + '/symbols', {
                method: 'PUT', body: JSON.stringify({ symbols })
              });
              await loadStrategySubscriptions(uid);
            });
            action.appendChild(update);
          }
          const cancel = document.createElement('button');
          cancel.className = 'btn small danger';
          cancel.innerText = 'Cancel';
          if (manualFno) cancel.style.marginLeft = '4px';
          cancel.addEventListener('click', async function () {
            if (!confirm('Cancel strategy #' + row.id + '?')) return;
            await ensureCsrf();
            await fetchJson('/api/strategies/subscriptions/' + encodeURIComponent(row.id) + '/cancel', { method: 'POST' });
            await loadStrategySubscriptions(uid);
          });
          action.appendChild(cancel);
        } else {
          action.innerText = '-';
        }
        tr.appendChild(action);
        tbody.appendChild(tr);
      });
    } catch (e) {
      if(sequence!==strategySubscriptionLoadSeq)return;
      tbody.innerHTML = '<tr><td colspan="9">Error loading strategies</td></tr>';
      console.error('Failed to load strategy subscriptions', e);
    }
  }

  function prefillPlaceOrderFormFromRequestRow(req) {
    try {
      if (!req) return;
      const exSel = document.getElementById('exchange'); const instrSel = document.getElementById('instrument'); const strikeSel = document.getElementById('strikePrice'); const expirySel = document.getElementById('expiry'); const optSel = document.getElementById('optionType');
      function ensureSelectValue(sel, val) { if (!sel) return; const v = val == null ? '' : String(val); if (v && !Array.from(sel.options).some(o => String(o.value) === v)) { const opt = document.createElement('option'); opt.value = v; opt.textContent = v; sel.appendChild(opt); } sel.value = v; }
      ensureSelectValue(exSel, req.exchange || req.exch || null); try { exSel && exSel.dispatchEvent(new Event('change')); } catch (e) {}
      ensureSelectValue(instrSel, req.symbol || req.instrument || ''); ensureSelectValue(strikeSel, req.strikePrice != null ? req.strikePrice : (req.strike || '')); ensureSelectValue(expirySel, req.expiry || ''); ensureSelectValue(optSel, req.optionType || '');
      const setVal = (id, v) => { const el = document.getElementById(id); if (el) el.value = (v == null ? '' : String(v)); };
      setVal('entryPrice', req.entryPrice != null ? req.entryPrice : (req.entry || '')); setVal('stopLoss', req.stopLoss != null ? req.stopLoss : (req.stop_loss || '')); setVal('target1', req.target1 != null ? req.target1 : (req.t1 || '')); setVal('target2', req.target2 != null ? req.target2 : (req.t2 || '')); setVal('target3', req.target3 != null ? req.target3 : (req.t3 || '')); setVal('quantity', req.quantity != null ? req.quantity : (req.qty || '')); setVal('spotScripCode', req.spotScripCode != null ? req.spotScripCode : '');
      const intr = document.getElementById('intraday'); if (intr) intr.checked = !!(req.intraday); const tsl = document.getElementById('tslEnabled'); if (tsl) tsl.checked = !!(req.tslEnabled); const usp = document.getElementById('useSpotPrice'); if (usp) usp.checked = !!(req.useSpotPrice); const use = document.getElementById('useSpotForEntry'); if (use) use.checked = !!(req.useSpotForEntry); const uss = document.getElementById('useSpotForSl'); if (uss) uss.checked = !!(req.useSpotForSl); const ust = document.getElementById('useSpotForTarget'); if (ust) ust.checked = !!(req.useSpotForTarget);
      const composer=document.getElementById('manualOrderComposer');if(composer)composer.open=true;
      const panel = composer || document.getElementById('placeOrderPanel'); if (panel && panel.scrollIntoView) panel.scrollIntoView({ behavior: 'smooth', block: 'start' });
    } catch (e) { console.debug('prefillPlaceOrderFormFromRequestRow failed', e); }
  }

  function wireUserCreation() {
    const btn = document.getElementById('createUserBtn'); if (!btn) return;
    btn.addEventListener('click', async function() {
      const nameInput = document.getElementById('newUserName'); const pwInput = document.getElementById('newUserPassword'); const custIdInput = document.getElementById('newUserCustomerId'); const username = nameInput ? nameInput.value.trim() : ''; const password = pwInput ? pwInput.value.trim() : ''; const customerId = custIdInput ? custIdInput.value.trim() : '';
      if (!username) { alert('Username is required'); return; }
      if (!password) { alert('Password is required'); return; }
      try { await ensureCsrf(); const payload = { username: username, password: password }; if (customerId) payload.customerId = customerId; const res = await fetchJson('/admin/app-users', { method: 'POST', body: JSON.stringify(payload) }); if (res && res.id) { if (nameInput) nameInput.value = ''; if (pwInput) pwInput.value = ''; if (custIdInput) custIdInput.value = ''; await loadUsers(); alert('User created: ' + res.username); } else { alert('Failed to create user'); } } catch (e) { alert('Error creating user: ' + (e.message || e)); }
    });
  }

  // Expose functions
  window.loadUsers = loadUsers; window.loadRequestedOrdersForUser = loadRequestedOrdersForUser; window.loadExecutedForUser = loadExecutedForUser; window.loadBrokers = loadBrokers; window.selectUser = selectUser; window.fetchInstrumentsForExchange = fetchInstrumentsForExchange; window.populateInstruments = populateInstruments; window.fetchStrikes = fetchStrikes; window.fetchExpiries = fetchExpiries;
  // Build qualified key helper needed by fetchOptionLtpAndPopulateEntry
  function fetchUnderlyingAndSelectNearestStrike(exchange, instrument, strikes) {
      if (!exchange || !instrument || !strikes || strikes.length === 0) return;
      const underlyingExchangeMap = { 'NF': 'NSE', 'BF': 'BSE' };
      const mappedExchange = underlyingExchangeMap[exchange] || exchange;
      fetchMStockLtp({ exchange: mappedExchange, instrument }).then(ltp => {
          if (ltp == null || document.getElementById('exchange').value !== exchange || document.getElementById('instrument').value !== instrument || document.getElementById('strikePrice').value) return;
          let nearestStrike = null; let minDiff = Infinity;
          for (const strike of strikes) { const strikeVal = parseFloat(strike); const diff = Math.abs(strikeVal - ltp); if (diff < minDiff) { minDiff = diff; nearestStrike = strike; } }
          if (nearestStrike) { const strikeSelect = document.getElementById('strikePrice'); if (strikeSelect) { strikeSelect.value = nearestStrike; strikeSelect.dispatchEvent(new Event('change')); } }
      }).catch(() => {});
  }
  function fetchOptionLtpAndPopulateEntry() {
      const exchange = document.getElementById('exchange').value; const instrument = document.getElementById('instrument').value; const strikePrice = document.getElementById('strikePrice').value; const optionType = document.getElementById('optionType').value || 'CE'; const expiry = document.getElementById('expiry').value;
      const noStrikeExchanges = new Set(['NC','BC']); const isNoStrike = noStrikeExchanges.has((exchange || '').toUpperCase());
      if (isNoStrike) {
          if (!exchange || !instrument) return;
          const underlyingExchangeMap = { 'NF': 'NSE', 'BF': 'BSE', 'NC': 'NSE', 'BC': 'BSE' }; const mappedExchange = underlyingExchangeMap[exchange] || exchange;
          fetchMStockLtp({ exchange: mappedExchange, instrument }).then(ltp => { if (ltp != null) document.getElementById('entryPrice').value = ltp; }).catch(() => {});
          return;
      }
      if (!exchange || !instrument || !strikePrice || !expiry) return;
      const entryPriceInput = document.getElementById('entryPrice');
      const previousEntry = entryPriceInput.value;
      fetchMStockLtp({ exchange, instrument, strikePrice, optionType, expiry }).then(ltp => {
        if (ltp != null && document.getElementById('exchange').value === exchange && document.getElementById('instrument').value === instrument && document.getElementById('strikePrice').value === strikePrice && (document.getElementById('optionType').value || 'CE') === optionType && document.getElementById('expiry').value === expiry && entryPriceInput.value === previousEntry) entryPriceInput.value = ltp;
      }).catch(() => {});
  }

  document.addEventListener('DOMContentLoaded', async function(){
    const tradeChartClose = document.getElementById('tradeChartCloseBtn');
    if (tradeChartClose) tradeChartClose.addEventListener('click', closeRequestChart);
    const tradeChartModal = document.getElementById('tradeChartModal');
    if (tradeChartModal) tradeChartModal.addEventListener('click', function (event) { if (event.target === tradeChartModal) closeRequestChart(); });
    document.addEventListener('keydown', function (event) { if (event.key === 'Escape') closeRequestChart(); });
    await ensureCsrf();
    await loadCurrentSession();
    applySessionMode();
    ensureDefaultStatusSelection();
    window.currentUserTab = window.currentUserTab || 'trading';
    renderUserTabs();
    showUserTab(window.currentUserTab);
    loadUsers().catch(function(){});
    wireAdminForm();
    wireBrokersUI();
    wireAccountUI();
    wireScriptMasterPanel();
    wirePlaceOrderForm();
    await loadStrategyTemplates();
    wireStrategyPanel();
    loadStrategySubscriptions(window.selectedUserId).catch(function(){});
    wireStatusFilter();
    wireRequestPagination();
    wireExecutedPagination();
    wireUserCreation();
    wireAnalytics();
    startAdminWs();
  });

  let pnlRefreshPending=false;
  setInterval(async function(){
    if(document.hidden || pnlRefreshPending || !window.selectedUserId || !['trading','simulator'].includes(window.currentUserTab)
        || !document.querySelector('[data-server-pnl="true"]') || document.querySelector('dialog[open]'))return;
    pnlRefreshPending=true;
    try{await loadExecutedForUser(window.selectedUserId,getSelectedStatuses(),currentExecPage,currentTradeScope());}
    finally{pnlRefreshPending=false;}
  },15000);
})();
