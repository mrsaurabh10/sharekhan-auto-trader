(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const money = value => typeof value === 'number' && Number.isFinite(value)
    ? new Intl.NumberFormat('en-IN', {style: 'currency', currency: 'INR'}).format(value) : '—';
  let timer, ticker, request, snapshot = null, snapshotKey = '', healthy = false, stopped = false;
  const selection = () => ({stockCode: Number($('ccStock').value), callCode: Number($('ccCall').value) || null, lots: Number($('ccLots').value)});
  const key = () => JSON.stringify(selection());
  const recent = at => at && Date.now() - Date.parse(at) >= -1000 && Date.now() - Date.parse(at) <= 5000;
  const time = at => at ? new Date(at).toLocaleString('en-IN', {timeZone: 'Asia/Kolkata', day: '2-digit', month: 'short', hour: '2-digit', minute: '2-digit', second: '2-digit'}) + ' IST' : 'Waiting for a quote';
  const fresh = (q, field) => healthy && q && q[field + 'Fresh'] && recent(q[field === 'ltp' ? 'ltpAt' : 'bookAt']);

  function render() {
    const s = snapshotKey === key() ? snapshot : null;
    const stock = s?.stock, call = s?.call;
    $('ccStockLtp').textContent = money(stock?.ltp);
    $('ccOptionLtp').textContent = money(call?.ltp);
    $('ccStockQuoteAt').textContent = stock?.ltpAt ? `${time(stock.ltpAt)} · ${s.stockMarketClosed ? 'Market closed · last available' : fresh(stock, 'ltp') ? 'Live' : 'Last available / stale'}` : selection().stockCode ? 'No saved stock LTP. Reconnect market data if the session has expired.' : 'Waiting for stock LTP';
    $('ccOptionQuoteAt').textContent = call?.ltpAt ? `${time(call.ltpAt)} · ${s.callMarketClosed ? 'Market closed · last available' : fresh(call, 'ltp') ? 'Live' : 'Last available / stale'}` : selection().callCode ? 'No saved call LTP. Reconnect market data if the session has expired.' : 'Select a call to see its LTP';
    $('ccLotSize').textContent = s?.lotSize ? `${s.lotSize} shares` : '—';
    $('ccLtpPremiumNote').textContent = call?.ltpAt ? (s.callMarketClosed ? 'Last available LTP × lot size · market closed' : fresh(call, 'ltp') ? 'LTP × contract lot size' : 'Last available LTP × lot size · stale') : 'LTP × contract lot size';
    $('ccLtpPremiumLot').textContent = call?.ltp > 0 && call?.ltpAt && s.lotSize ? money(call.ltp * s.lotSize) : '—';
    $('ccBidPremiumLot').textContent = !s?.callMarketClosed && fresh(call, 'book') && s.lotSize ? money(call.bid * s.lotSize) : '—';
    $('ccBidPremiumTotal').textContent = !s?.callMarketClosed && fresh(call, 'book') && s.lotSize ? money(call.bid * s.lotSize * selection().lots) : '—';
    $('ccSelectedLots').textContent = `${selection().lots || '—'} lot(s) selected`;
    $('ccMarketBook').textContent = s ? `Stock bid / ask: ${money(stock?.bid)} / ${money(stock?.ask)}. Call bid / ask: ${money(call?.bid)} / ${money(call?.ask)}.${call?.bookAt ? ' Call book: ' + time(call.bookAt) + '.' : ''}${call && (s.callMarketClosed || !fresh(call, 'book')) ? ' Call bid is unavailable or stale; collectible premium is withheld.' : ''}${call && fresh(call, 'book') && !s.sufficientBidDepth ? ' Displayed bid quantity does not cover all selected shares; premium is indicative.' : ''}` : '';
    $('ccMarket').classList.toggle('cc-market-stale', !!s && (!fresh(stock, 'ltp') || (!!call && !fresh(call, 'ltp'))));
  }

  async function poll() {
    clearTimeout(timer);
    if (stopped || document.hidden) return;
    const selected = selection(), selectedKey = key();
    if (!selected.stockCode || !Number.isInteger(selected.lots) || selected.lots < 1 || selected.lots > 1000) {
      $('ccMarketStatus').textContent = selected.stockCode ? 'Enter 1–1000 whole lots.' : 'Select a stock. Quotes will update automatically every 3 seconds.';
      render(); return;
    }
    const controller = new AbortController(); request = controller;
    const timeout = setTimeout(() => controller.abort(), 10000);
    try {
      const params = new URLSearchParams({stockCode: selected.stockCode, lots: selected.lots});
      if (selected.callCode) params.set('callCode', selected.callCode);
      const response = await fetch('/api/covered-calls/quotes?' + params, {signal: controller.signal, cache: 'no-store', headers: {Accept: 'application/json'}});
      if (!response.ok) throw new Error('Quotes unavailable');
      const value = await response.json();
      if (selectedKey !== key() || stopped || document.hidden) return;
      snapshot = value; snapshotKey = selectedKey; healthy = true;
      $('ccMarketStatus').textContent = (value.stockMarketClosed && (!value.call || value.callMarketClosed) ? 'Market closed · showing dated last available prices · checked ' : 'Auto-refresh every 3 seconds · checked ') + time(value.checkedAt) + '. Premiums are before charges; LTP is not a guaranteed selling price.';
    } catch (error) {
      if (request !== controller || selectedKey !== key() || stopped || document.hidden) return;
      healthy = false;
      $('ccMarketStatus').textContent = 'Quote update unavailable. Retrying automatically; any retained price is marked stale.';
    } finally {
      clearTimeout(timeout);
      if (request === controller) {
        request = null; render();
        if (!stopped && !document.hidden) timer = setTimeout(poll, 3000);
      }
    }
  }
  function restart() {
    clearTimeout(timer);
    if (request) {const old = request; request = null; old.abort();}
    if (snapshotKey !== key()) {snapshot = null; snapshotKey = ''; healthy = false;}
    render();
    if (!document.hidden && !stopped) poll();
  }
  for (const id of ['ccCall']) $(id).addEventListener('change', restart);
  $('ccLots').addEventListener('input', restart);
  window.addEventListener('covered-call-selection', restart);
  document.addEventListener('visibilitychange', () => {
    restart();
    if (document.hidden) $('ccMarketStatus').textContent = 'Live updates paused while this page is hidden.';
  });
  window.addEventListener('pagehide', () => {stopped = true; clearTimeout(timer); clearInterval(ticker); if (request) request.abort();});
  window.addEventListener('pageshow', () => {stopped = false; clearInterval(ticker); ticker = setInterval(() => {if (!document.hidden) render();}, 1000); restart();});
  ticker = setInterval(() => {if (!document.hidden) render();}, 1000);
  restart();
})();
