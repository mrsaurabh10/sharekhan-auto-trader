/* Reusable exchange → listed option-underlying selector. Values come from the server instrument master. */
(() => {
  const mounted=new WeakMap();
  function mount(container, input, load) {
    if(mounted.has(container))return mounted.get(container);
    const exchange=container.querySelector('[data-instrument-exchange]');
    const symbol=container.querySelector('[data-instrument-symbol]');
    const status=container.querySelector('[data-instrument-status]');
    const originalRow=input.closest('label') || input.closest('.form-row');
    let generation=0, enabled=false, loading=false, available=[];
    async function refresh(preferred='') {
      const current=++generation; loading=true; available=[]; input.value='';
      symbol.replaceChildren(new Option('Loading symbols…',''));symbol.disabled=true;
      status.textContent='Loading listed option underlyings…';
      try {
        const result=await load('/api/strategies/instruments?exchange='+encodeURIComponent(exchange.value));
        if(current!==generation)return;
        available=Array.isArray(result.symbols)?result.symbols:[];
        symbol.replaceChildren(new Option('Select a symbol',''),...available.map(value=>new Option(value,value)));
        const value=preferred==='NGAS'?'NATURALGAS':preferred==='NIFTY50'?'NIFTY':preferred;
        symbol.value=available.includes(value)?value:'';input.value=symbol.value;
        symbol.disabled=!available.length;
        status.textContent=available.length?'Only symbols with listed options on this exchange are shown.':'No eligible listed options are available on this exchange.';
      } catch(error) {
        if(current!==generation)return;
        status.textContent=error.message || 'Unable to load symbols. Select the exchange to retry.';
        symbol.replaceChildren(new Option('Symbols unavailable',''));
      } finally {if(current===generation)loading=false;}
    }
    exchange.addEventListener('change',()=>refresh());
    symbol.addEventListener('change',()=>{input.value=symbol.value;});
    const picker={
      async configure(options) {
        enabled=!!options.enabled;++generation;loading=false;container.hidden=!enabled;
        exchange.disabled=!enabled;symbol.disabled=!enabled;input.disabled=enabled;
        if(originalRow)originalRow.style.display=enabled?'none':'';
        if(!enabled)return;
        exchange.value=options.exchange || 'NC';await refresh(options.symbol || '');
      },
      selection() {
        if(!enabled)return {};
        if(loading)throw new Error('Wait for the symbol list to finish loading.');
        if(!available.includes(symbol.value))throw new Error('Select an exchange and a listed symbol.');
        return {exchange:exchange.value,symbol:symbol.value};
      }
    };
    mounted.set(container,picker);return picker;
  }
  window.StrategyInstrumentPicker={mount};
})();
