(() => {
  'use strict';
  const $=id=>document.getElementById(id);
  const money=n=>n!==null&&n!==undefined&&Number.isFinite(Number(n))?new Intl.NumberFormat('en-IN',{style:'currency',currency:'INR'}).format(Number(n)):'Unavailable';
  const el=(tag,text)=>{const n=document.createElement(tag);if(text!==undefined)n.textContent=text;return n;};
  let revision=0,request=null,selected=null,review=null,busy=false;
  const dialog=$('ccCloseDialog');
  async function api(path,body,signal){
    const headers={Accept:'application/json'};
    if(body!==undefined){headers['Content-Type']='application/json';headers[document.querySelector('meta[name="cc-csrf-header"]').content]=document.querySelector('meta[name="cc-csrf-token"]').content;}
    const controller=signal?null:new AbortController();const timeout=controller?setTimeout(()=>controller.abort(),35000):null;try{const response=await fetch(path,{method:body===undefined?'GET':'POST',cache:'no-store',headers,signal:signal||controller.signal,body:body===undefined?undefined:JSON.stringify(body)});const value=await response.json().catch(()=>({}));if(!response.ok)throw new Error(value.message||'Combined exit unavailable; check the existing broker orders.');return value;}finally{if(timeout)clearTimeout(timeout);}
  }
  function path(id,action){return '/api/covered-calls/'+encodeURIComponent(id)+'/'+action;}
  function prices(){return {callLimit:Number($('ccCloseCallLimit').value),stockLimit:Number($('ccCloseStockLimit').value)};}
  function invalidate(){review=null;$('ccCloseConfirm').disabled=true;$('ccCloseEstimate').textContent='Review both limit prices to calculate combined gross P&L.';}
  function disable(value){busy=value;for(const id of ['ccCloseCallLimit','ccCloseStockLimit','ccClosePreview','ccCloseBack'])$(id).disabled=value||id==='ccCloseCallLimit'&&!!selected?.value.callAlreadyClosed;$('ccCloseConfirm').disabled=value||!review||!review.canConfirm;}
  async function open(position,brokerId){
    if(dialog.open||$('ccConfirm').open||busy)return;
    selected={id:position.id,brokerId,value:{}};review=null;$('ccCloseError').textContent='';$('ccCloseTitle').textContent='Close covered call';$('ccCloseAllocation').textContent='Loading the exact allocated position…';$('ccCloseSession').textContent='';$('ccCloseReferences').textContent='';$('ccCloseMark').textContent='';$('ccCloseCallLimit').value='';$('ccCloseStockLimit').value='';invalidate();dialog.showModal();disable(true);
    try{
      const value=await api(path(position.id,'close-review'));
      if(!dialog.open||selected?.id!==position.id||$('ccAccount').value!==brokerId)throw new Error('Account changed. Review again.');
      selected.value=value;
      $('ccCloseTitle').textContent=value.callAlreadyClosed?'Close remaining allocated shares':'Close covered call';$('ccCloseCallLabel').textContent=value.callAlreadyClosed?'Actual call buyback price · already closed (₹)':'Maximum call buyback price (₹)';
      $('ccCloseAllocation').textContent=`${value.symbol} · ${value.expiry} · ₹${value.strike} CE · ${value.units} allocated shares. Stock cost ${money(value.stockCost)}; call entry premium ${money(value.callPremium)}.`;
      $('ccCloseSession').textContent=(value.sessionOpen?'Eligible submission time. ':'Outside the normal stock exit window. ')+value.sessionMessage;
      const stock=value.market?.stock,call=value.market?.call;
      const quoteLabel=(q,closed)=>q?.ltp>0&&q?.ltpAt?`${money(q.ltp)} · ${new Date(q.ltpAt).toLocaleString('en-IN',{timeZone:'Asia/Kolkata'})} IST · ${closed?'market closed / last available':q.ltpFresh?'live':'last available / stale'}`:'unavailable';
      $('ccCloseReferences').textContent=`Stock LTP: ${quoteLabel(stock,value.market?.stockMarketClosed)}. Call LTP: ${quoteLabel(call,value.market?.callMarketClosed)}. Stock bid: ${stock?.bookFresh?money(stock.bid):'unavailable or stale'} · Call ask: ${call?.bookFresh?money(call.ask):'unavailable or stale'}. Quotes are indicative; your limits are not changed automatically.`;
      $('ccCloseMark').textContent='Indicative combined gross P&L at the quoted bid/ask: '+money(value.combinedMarkGrossPnl)+' · before charges';
      if(value.stockExitReason)$('ccCloseError').textContent=value.stockExitReason;
      $('ccCloseCallLimit').value=value.callAlreadyClosed?value.callActualBuyback:value.callLimit??(call?.bookFresh?call.ask:'');
      $('ccCloseStockLimit').value=value.stockLimit??(stock?.bookFresh?stock.bid:'');
      $('ccCloseCallLimit').step=value.callTick||'0.05';$('ccCloseStockLimit').step=value.stockTick||'0.05';$('ccCloseCallLimit').min=value.callTick||'0.05';$('ccCloseStockLimit').min=value.stockTick||'0.05';
      $('ccCloseConfirm').textContent=value.callAlreadyClosed?'Confirm stock exit':'Confirm both exits';
      if(value.callAlreadyClosed)$('ccCloseReferences').textContent+=` Call already closed at ${money(value.callActualBuyback)}; no second call buyback will be sent.`;
    }catch(error){$('ccCloseError').textContent=error.message;}
    finally{disable(false);}
  }
  $('ccCloseForm').addEventListener('submit',async event=>{
    event.preventDefault();if(busy||!selected)return;invalidate();disable(true);$('ccCloseError').textContent='';
    try{
      if($('ccAccount').value!==selected.brokerId)throw new Error('Account changed. Close this review and select the position again.');
      const limits=prices();const value=await api(path(selected.id,'close-preview'),limits);
      review={...value,limits};
      if(value.stockExitReason)$('ccCloseError').textContent=value.stockExitReason;
      $('ccCloseEstimate').textContent=`At reviewed limits: ${value.callAlreadyClosed?'call already closed at':'BUY call at no more than'} ${money(value.reviewCallLimit)}, then SELL exactly ${value.units} shares at no less than ${money(value.reviewStockLimit)}. Combined gross P&L: ${money(value.combinedAtLimits)} before charges. ${value.canConfirm?'Confirm to approve these two legs.':'Submission is unavailable now; refresh and review during the eligible stock session or check the existing exit.'}`;
    }catch(error){$('ccCloseError').textContent=error.message;}
    finally{disable(false);}
  });
  $('ccCloseConfirm').addEventListener('click',async()=>{
    if(busy||!selected||!review?.canConfirm)return;
    const limits=prices();if(limits.callLimit!==review.limits.callLimit||limits.stockLimit!==review.limits.stockLimit){invalidate();return;}
    disable(true);$('ccCloseError').textContent='';
    try{
      if($('ccAccount').value!==selected.brokerId)throw new Error('Account changed; review again.');
      const requestKey=Array.from(crypto.getRandomValues(new Uint8Array(16)),b=>b.toString(16).padStart(2,'0')).join('');
      await api(path(selected.id,'close-both'),{...limits,requestKey,fingerprint:review.fingerprint});
      dialog.close();window.dispatchEvent(new Event('covered-call-exit-update'));
    }catch(error){$('ccCloseError').textContent=error.message;invalidate();window.dispatchEvent(new Event('covered-call-exit-update'));}
    finally{disable(false);}
  });
  for(const id of ['ccCloseCallLimit','ccCloseStockLimit'])$(id).addEventListener('input',invalidate);
  $('ccCloseBack').addEventListener('click',()=>{if(!busy)dialog.close();});
  dialog.addEventListener('cancel',event=>{if(busy)event.preventDefault();});
  dialog.addEventListener('close',()=>{selected=null;review=null;});
  window.addEventListener('covered-call-positions',async event=>{
    const {brokerId,positions}=event.detail;const generation=++revision;if(request)request.abort();const controller=new AbortController();request=controller;
    try{
      const rows=await api('/api/covered-calls/close-jobs?brokerId='+encodeURIComponent(brokerId),undefined,controller.signal);
      if(generation!==revision||$('ccAccount').value!==brokerId)return;
      const jobs=new Map(rows.map(j=>[j.positionId,j]));
      for(const p of positions){
        if(p.kind!=='SELL_CALL')continue;const card=$('ccPosition-'+p.id);if(!card)continue;const job=jobs.get(p.id);
        if(job){
          const box=el('section');box.className='cc-exit-status';box.dataset.open=String(job.state!=='CLOSED');
          box.append(el('h4',job.state==='CLOSED'?'Both legs closed':job.callClosed?'Call closed · shares still open':'Combined exit in progress / needs review'));
          box.append(el('p',job.message),el('p',`Call buyback: ${job.callStatus||'not submitted'} · ${job.callFilled}/${job.units} filled · ${job.callRemaining} remaining · ${job.callInitiallyClosed?'closed before this plan':'limit '+money(job.callLimit)} · average fill ${money(job.callFillPrice)}${job.callOrderId?' · order '+job.callOrderId:''}`));
          box.append(el('p',`Allocated stock sale: ${job.stockStatus||'not submitted'} · ${job.stockFilled}/${job.units} sold · ${job.stockRemaining} shares still open · limit ${money(job.stockLimit)} · average fill ${money(job.stockFillPrice)}${job.stockOrderId?' · order '+job.stockOrderId:''}`));
          box.append(el('p',`Realised gross P&L so far: ${money(job.realizedGrossPnl)} · Combined gross at remaining limits: ${money(job.combinedAtLimits)} · before charges.`));
          if(job.state==='CLOSED')box.append(el('strong','Actual combined gross P&L: '+money(job.actualCombinedGrossPnl)+' before charges'));
          if(job.canResume){const button=el('button','Review remaining exit');button.type='button';button.addEventListener('click',()=>open(p,brokerId));box.append(button);}
          if(job.canPause){const button=el('button','Pause follow-up stock sale');button.type='button';button.addEventListener('click',async()=>{button.disabled=true;try{await api(path(p.id,'pause-stock-exit'),{});window.dispatchEvent(new Event('covered-call-exit-update'));}catch(e){box.append(el('p',e.message));button.disabled=false;}});box.append(button,el('small',' Pausing does not cancel an existing call buyback order.'));}
          card.append(box);
        }else if(!p.closeJobId&&p.trades.some(t=>['EXECUTED','EXITED_SUCCESS'].includes(t.status))){
          const button=el('button',p.trades.some(t=>t.status==='EXITED_SUCCESS')?'Review sale of allocated shares':'Close both · review limits');button.className='primary';button.type='button';button.addEventListener('click',()=>open(p,brokerId));card.append(button);
        }
      }
    }catch(error){if(error.name!=='AbortError'&&generation===revision&&$('ccAccount').value===brokerId){const note=el('p','Combined-exit status unavailable. Refresh before placing another exit.');note.className='cc-error';$('ccPositions').append(note);}}
    finally{if(request===controller)request=null;}
  });
  window.addEventListener('pagehide',()=>{revision++;if(request)request.abort();});
})();
