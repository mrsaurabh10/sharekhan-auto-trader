# Three Candles — exchange and symbol selection

The portal and admin form now share an exchange → symbol dropdown. The catalogue
comes from the instrument master and shows option underlyings on NSE, BSE or MCX.
`NGAS` is accepted by the API as an alias for `NATURALGAS`. Other listed symbols do
not require a code whitelist. A selected symbol must have a uniquely resolved
underlying, eligible listed options, and valid tick/lot metadata; missing data
blocks evaluation with a reason.

`exchange` is persisted on strategy subscriptions and runs. It is part of both
enrollment matching and generic run identity. Scheduled evaluation and “Change
lots” preserve the selected market; equal symbols on different exchanges cannot
share a run or candle cache. The common picker and resolver are reusable; only
Three Candles is migrated in this change. Other strategies keep their existing
selection and trading rules.

## Reference indices and tradable contracts

Spot/index rows supply reference identity and prices; their lot size does not size
an option position. The selected option contract supplies the trading lot. For
index options (master type OI), an index row without a tick uses the strategy's
existing 0.05 reference breakout increment. This is a strategy increment, not a
claim that the spot index itself trades on a tick grid. Stocks require their
explicit positive reference tick; MCX futures still require positive lot/tick
metadata. Explicit invalid ticks are rejected everywhere. Missing NSE/BSE option
ticks are accepted consistently with the standard execution pipeline, which uses
its existing 0.05 order-price grid; no master rows are rewritten or lot sizes guessed.

## Commodity candle provider

The generic path honors the existing commodity data policy for the selected account:
Simulator uses its configured candle provider (including SHOONYA_TPS), and broker
accounts retain their configured adapter policy. With Shoonya selected, the existing
loader retains the Sharekhan prior-session EMA seed and uses only completed Shoonya
bars for today. It never substitutes tick-built current bars when that provider has
missing data. The 200-bar warmup, full-session continuity, three-candle signal and
entry-session guards remain unchanged. Waiting messages identify the selected
commodity candle source, including after the entry cutoff without fetching candles.

## Generic execution

Requests with an explicit exchange use one common evaluation path and the existing
standard request/order/run pipeline. The selected account determines the execution
adapter, including Simulator. Existing account ownership, readiness, adapter and
execution checks still apply. MCX currently requires the existing Simulator or
Sharekhan adapter; unsupported adapters are rejected explicitly.

NSE/BSE use the selected cash/index underlying and matching NF/BF options. MCX uses
futures candles: choose the nearest eligible option expiry after today, then the
nearest listed future expiring on or after that expiry for the same exchange and
symbol. Missing or duplicate underlying mappings fail closed. This is a mapping
from the current master, not an assertion of exchange-certified contract linkage;
contracts whose linkage cannot be inferred from that ordering need a dedicated
adapter before use. No fallback to a different symbol or exchange is permitted.

The signal rules are the existing three same-colour completed five-minute candles
and matching EMA20 direction, with at least 200 seed observations and a contiguous
current session. Enter in the fourth candle only, one underlying tick beyond C3;
stop at C3's opposite extreme and target 1R from the observed underlying entry.
The selected exchange session and underlying tick replace the Nifty constants.
Generic subscriptions keep the fixed C3/1R bracket and have no Nifty-specific
50-point swing trailing. Normal execution/exit semantics, including broker fills,
apply; generic results must not be assumed equal to the older paper model.

Fresh exact underlying and option books plus displayed full ask quantity are
required before submission. A server-authored signal decision is persisted through
the normal pipeline; first submission and subsequent entry repricing recheck the
fourth-candle window, underlying identity, quote age and breakout/bracket. An entry
submitted before cancellation can still fill at the broker and remains subject to
normal reconciliation. One unresolved position per instrument/account and one filled
trade per completed colour run are enforced from the persisted ledger. Generic and
legacy Nifty fills share the account's Nifty ledger.

NSE/BSE entries run from 09:30 (first complete triple) until 15:30, with session close
requested at 15:30. MCX uses the existing commodity session adapter: 09:00 candles,
first triple at 09:15, entries before 23:00, and close requested from 23:20 IST.
Feed collection is retained before entry time and for open positions after pause.
The existing session calendar/data coverage checks still apply; no new exchange
holiday or seasonal-session calendar is introduced.

The daily loss control remains ₹3,000 × original selected lots across CE/PE for the
instrument and broker account. The shared run coordinator handles closures. The
generic daily ledger includes app-estimated charges for equities; MCX P&L excludes
fees because the existing MCX fee model is unavailable. This is an observed loss
trigger, not a guaranteed loss cap or evidence of profitability.

New nullable `exchange` columns are needed on `strategy_subscriptions` and
`strategy_runs`; the existing Hibernate schema-update configuration creates them
on rollout. Existing rows remain null. No rollout, subscription activation or
broker order is part of this source change.

## Legacy Nifty compatibility

The existing template ID `NIFTY_THREE_CANDLE_ATM` is retained. Existing Nifty
subscriptions/requests with no exchange keep their original Simulator execution,
swing trailing and persisted run identity. Changing their lot size does not
implicitly migrate them. New dropdown configurations always supply an exchange
and use generic execution. The historical implementation is documented below.

---

# Nifty Three Candles

Template: `NIFTY_THREE_CANDLE_ATM`; source: `strategy:NIFTY_THREE_CANDLE_ATM`.

This template accepts only an active Simulator account owned by the requesting user.
The selected lot count (1–1000) is multiplied by the lot size from the selected contract's current master metadata. CE and PE
share one position limit and a ₹3,000 × selected lots daily paper loss control for this strategy
and broker account. No subscription is created by installing this code.

## Frozen signals and exits

- Nifty spot, regular 5-minute candles. At least 200 completed indicator candles
  are required, and today's candles must be complete from 09:15 through C3.
- CE: three consecutive green candles; EMA20 at C3 close exceeds EMA20 three
  observed bars earlier. Enter during the fourth candle only, above C3 high.
- PE: three consecutive red candles; EMA20 at C3 close is below EMA20 three bars
  earlier. Enter during the fourth candle only, below C3 low.
- Strict breaks use the 0.05-point grid increment. Doji bars do not qualify. No
  volume, body/wick, ADX, sharp-fall or overextension conditions apply.
- CE stop is C3 low; PE stop is C3 high. The target is 1R from the observed spot
  entry. Original C3 stop and 1R target stay fixed; no target splitting.
- When the original entry-to-C3-stop distance is strictly greater than 50 spot
  points, a confirmed five-minute swing may tighten the active stop. CE uses a
  swing low minus 2 points; PE uses a swing high plus 2 points. The pivot must be
  strictly lower/higher than one completed neighbour on each side, begin after
  entry, and wait until the right neighbour closes. A new stop must be strictly
  beyond entry on the profitable spot side and tighter than the current stop.
  This is spot profit protection, not a guarantee of positive option net P&L.
  The active level persists separately in `trailingSl`; original `stopLoss` and
  `target1` are unchanged, including for original risk and audit calculations.
  Existing executable book/depth guards still apply. Observed trail touches
  latch as `NIFTY_3C_TRAIL` while awaiting an executable exit book. Generic TSL
  remains disabled; the Nifty position manager owns this confirmed-swing rule.
- One position at a time across both sides and all subscriptions on this account.
  Patterns completed while the previous position was open cannot be entered later.
  One **filled trade per uninterrupted same-colour run**, across subscriptions on
  this account. A completed opposite-colour or doji candle resets eligibility;
  the forming candle cannot reset it. Rolling triples remain eligible until the
  first fill, so an unbroken/missed breakout or unavailable book does not consume
  the run. Persisted filled trades enforce this after restart or an early exit,
  including existing fills created before this rule was installed. The colour
  run is distinct from the application strategy-run lifecycle.
- Open positions are exited from 15:30 IST. Management continues after subscription
  pause or cancellation. A triggered exit remains pending if quotes/depth are
  unavailable and is retried without inventing a fill.

## Contract and execution model

Select the nearest listed unexpired NSE Nifty option expiry for the signal side,
then the strike nearest the current spot. Equal strike distances choose the lower
strike deterministically. Recheck the ATM identity after acquiring the entry lock.
Expiry-day contracts are eligible, matching the research's unrestricted session.

The paper broker writes ordinary request/trade rows with `SIM-N3C-` order IDs;
it does not invoke any real broker order interface. This strategy has its own
paper execution path so generic candle-close stop rules, partial targets, and
entry cutoffs cannot silently replace the frozen research rules.

Require a fresh (at most five seconds), coherent Sharekhan websocket option book
for the exact contract and exchange. Entries buy the ask with a full lot displayed
there; exits sell the bid with full displayed quantity. Unknown or insufficient
depth waits. The websocket adapter passes quantities only from explicit direct
top-of-book fields or a matching side/price in a depth object; total buy/sell volume
and side-ambiguous depth arrays are not treated as executable quantity.

Nifty entry and price exits also need a fresh exact NSE spot quote from the shared spot feed. Regular-session
candles currently use the existing MStock intraday/Sharekhan history adapter. That
is a different live feed from the saved DHAN research archive. No tick-level or
provider-parity claim is made. Polling is every two seconds, not exchange matching.
Depth consumption and latency across several independent strategies are not
modeled. Observe actual feed formats during the first regular-market session;
unsupported or unidentifiable formats must wait, not fall back to LTP fills.

## Daily loss and reporting

Daily loss uses this strategy's realized paper net P&L plus the open option marked
at its fresh bid, including the application's existing `legacy-option-lot-estimate`
charges. That tariff is an estimate, not reconciled broker contract-note charges.
An overdue position closed today counts in today's ledger. The daily-loss trigger
is persisted and prevents further CE/PE entries that day even if the eventual exit
quote improves. Mark-to-bid losses, gaps and stale/insufficient books can make final
loss exceed ₹3,000 × selected lots; the limit is reactive, not a guaranteed cap.

Stored trades distinguish spot entry/stop/target from actual option entry/exit
premiums. Audit events record spot R separately from option gross and estimated
net P&L. The PE rule is a mirrored simulator trial; the historical CE results do
not establish PE performance.

## Activation configuration

Use the normal authenticated strategy-start flow with an owned Simulator account:

```json
{
  "templateId": "NIFTY_THREE_CANDLE_ATM",
  "symbol": "NIFTY",
  "brokerCredentialsId": "<owned Simulator ID>",
  "lots": 1,
  "intraday": true,
  "riskSettings": {"amountMode": "PER_LOT", "maxLoss": 3000}
}
```

The portal pre-fills these trial settings. Server validation rejects real broker
accounts, invalid lot counts and additional run profit/trailing controls. Generic/manual
entry routes reject this reserved strategy source. Close All and ordinary manual
square-off route back to the paper bid-fill handler.

The first review point is 50 completed forward paper trades with no parameter
changes; it is a diagnostic checkpoint, not statistical proof. Review CE and PE
separately, quote/depth waits, stop latency, missed fourth-candle entries, actual
paper net, daily-limit overshoots and signal/source differences.

## Verification

Focused signal/contract/quote/paper tests, an H2 round-trip persistence test and a
concurrent-entry test cover the new behavior. Shared strategy, run, price-trigger,
simulator and broker-entry tests cover the integration. Java 21 Maven offline build,
JavaScript syntax checks and a manual code review are required before rollout.
No SonarQube scan is requested for this project.

## Entry diagnostics and quote timing

Quote freshness uses a clock sampled after reading the quote snapshots, including
paper entry and exit. A tick received during candle loading is eligible under the
same five-second limit. The fourth-candle deadline and snapshot freshness are
checked again after entry locks; slow data or locking never extends that window.

The subscription displays separate warmup counts, candle gaps, mixed candle
colors, EMA direction, expired-window, spot-quote and option-book blockers.
`trade_audit_events` retains `ENTRY_EVALUATION` events for this template when the
status/reason changes and at the first evaluation in each five-minute interval.
Events include subscription and broker IDs; unchanged two-second polls do not
create duplicate audit rows. Audit failure does not block evaluation. Historical
candle replay alone does not establish that executable depth was available.

## Shared spot feed

Nifty Three Candles, ADX/DMI spot reads, normal cash/spot entry-reference reads,
and the existing active-scrip polling dispatcher use `SpotQuoteService`.
Execution accounts and order adapters stay separate from data providers.

The service retains the existing Sharekhan LTP-only subscription and reads the
source-specific websocket snapshot, so another provider cannot overwrite its
provenance. If unavailable, it uses an exact Shoonya quote; a current provider
snapshot is eligible even when the last price change is older. MStock's existing
read-only LTP adapter is the next fallback: resolved instrument key, exchange and
returned instrument token must match its master row or the existing verified index mapping. MStock LTP has no last-change
timestamp; freshness describes the current response observation and bounded request
latency, not a claim that a new trade occurred. These fallbacks use existing REST
adapters; this change does not introduce MStock or Shoonya websocket clients.

All accepted observations retain price, provider, identity and receive time with a
five-second limit. Fallback calls are shared/throttled per spot, do not authenticate
or refresh credentials, and never relabel another provider as Sharekhan. Accepted
spot observations reach the normal entry/SL/target callbacks with their original
observation time. No synthetic price tick is created from an old cache read.

Admin GET `/api/strategies/spot-quote?scripCode=20000&exchange=NC` inspects source
snapshots and rejection reasons only; it does not subscribe, fetch, evaluate, or
place orders. Strategy signals, option-book execution gates and risk settings are
unchanged. A spot-data correction alone does not establish executable option depth.

## Strategy-owned Nifty subscription

An ACTIVE/TRIGGERED subscription owns a named `NC20000` LTP lease using the
resolved Nifty spot master. Ownership is acquired after enrollment/resume commits,
restored from persisted subscriptions on application startup, and reconciled by
the existing Nifty poll before its 09:30 entry gate. The feed is retained throughout
the active strategy lifetime, including premarket; existing socket/session rules
still govern when a real connection is available. No quote request or order is
created simply by acquiring ownership.

Open Nifty positions own separate leases, so pausing/cancelling entries does not
interrupt their spot monitoring. Reconciliation acquires position demand before
releasing subscription demand. Flat, inactive strategies release only their own
lease; ordinary requests and other consumers retain their references. The generic
open-trade reconnect path leaves these Nifty spot leases to the lifecycle manager.

A successful socket handshake restores strategy leases before ordinary open-trade
subscriptions. Leases survive a socket reset; observers and legacy trade counts
are rebuilt as before. Failed sends remain pending and retry idempotently. The
socket is closed for reconnect if the initial subscription frame cannot be sent.
Stale close/error callbacks do not invalidate a replacement connection.

The spot diagnostic response includes `websocketSubscription`: retained owners,
requested demand, connection state, whether a subscription frame was sent on this
connection, last actual websocket LTP receipt and five-second tick freshness.
States distinguish DISCONNECTED, PENDING_SUBSCRIBE, WAITING_FOR_TICKS, RECEIVING,
STALE and NOT_REQUESTED. Shoonya/MStock fallback quotes never mark websocket ticks
as received. No exchange/server acknowledgement is inferred from a local request.

Lot sizing is configurable in both strategy forms. Use **Change lots** on an active
subscription, or configure the same strategy and broker again. Resume a paused
subscription before resizing it. New lot counts apply to future entries; open
positions retain their filled quantity and ₹3,000-per-filled-lot loss threshold.
The combined daily CE/PE ledger and daily loss latch survive resizing and restarts.
Older saved ₹5,000 controls are normalized to ₹3,000 per lot on evaluation.


### Shared underlying quote verification

Explicit exchange/symbol Three Candles uses `ThreeCandleQuotes` for both signal
evaluation and normal execution admission/repricing. NC/BC references use the
existing `SpotQuoteService`: dedicated Sharekhan WS first, then an identity- and
timestamp-verified Shoonya or read-only MStock observation. A source label alone
does not authorize a fallback; it must be the exact observation issued by that
service and still satisfy its five-second provider/receipt freshness checks.
Provider provenance is retained. Signal windows, exact underlying/ATM identity,
bracket checks and risk limits remain enforced at admission and repricing.

MCX references and all selected option books use the dedicated Sharekhan cache
lane, preventing another provider's cache update from hiding a valid WS snapshot.
The WS parser preserves provider-declared MX/MCX exchange fields and MX-prefixed
tokens; numeric tokens alone never imply an exchange, and conflicting fields
remain rejected. Full entry quantity, coherent book and freshness checks still apply.

Administrator-only GET `/api/strategies/underlying-quote?scripCode=999901&exchange=BC`
(or MX/578249 for the currently listed Natural Gas future) probes the same trusted
underlying path. It can retrieve market data but never evaluates a strategy or
submits an order. Resolve codes from the instrument master as contracts expire.


### Exact option preparation and displayed quantity

Three Candles retains a named full-book route for the selected ATM option until
the fourth-candle window ends. This preparation is stream-only: it does not call
MStock instrument searches or REST quote fallbacks. Route changes transfer the
owner to the new ATM; expiry releases only this owner's demand, preserving other
strategies and open trades. Named demand survives reconnects.

For Sharekhan MX books, displayed quantity is contracts; one Natural Gas contract
is one requested lot, while its master lotSize=1250 is the position/P&L multiplier.
NF/BF displayed quantity remains units, so two SENSEX lots of20 require40 units.
Only the book-size comparison is converted. Request lots, executed position units,
P&L, stops, targets and daily loss limits retain their existing meanings. All
quantity, freshness, source, exchange, identity and coherent bid/ask checks remain
mandatory. Full book and lot/unit consistency are rechecked by normal execution
admission/repricing, alongside the current underlying and ATM identity.

The underlying is reread after option preparation and must still cross the
trigger inside the fourth candle; an ATM change warms the replacement and waits.
Failed book checks report the exact reason, option code, required quantity/unit,
displayed ask size, book timestamp and check timestamp in the strategy audit.
Administrator-only cache inspection
`GET /api/strategies/option-book?scripCode=586597&lots=1` resolves metadata from
the master and reports the same book check, separately exposing positionUnits,
requiredBookQuantity and bookQuantityUnit. Default inspection is cache-only.
Administrator `&watch=true` retains this exact full-book route for30seconds
through the same bounded feed service, for a market-data-only smoke check.
It never evaluates a strategy or submits an order.

The Dec1 16:00 historical rejection used a combined guard and retained no exact
book snapshot; its individual failing field cannot be proved retrospectively.
Live diagnosis subsequently observed MX586597 askQuantity69 against the old
required1250 for one lot, demonstrating the sizing defect. No hypothetical fill
or missed profit is claimed.

MCX futures reference ownership also uses named full-feed demand, restored on
reconnect; equity/index references retain LTP-only demand. Post-restart live
diagnosis observed MX LTP-only subscription sent/connected but no ticks, so
underlying readiness must be proved from actual received full-feed snapshots.


### Fixed underlying exits in the shared execution workflow

Explicit exchange/symbol Three Candles positions close on the fixed C3 underlying
stop or1R underlying target touch. Both generic sources use the normal atomic
exit claim, dispatcher, broker adapter, fill confirmation and recovery/chase.
They do not add a net-profitable equity-option premium floor or a candle-close
confirmation to these fixed levels, and post-fill ATR refresh does not alter them.
Other strategies retain their existing profitability/candle-close policies.
This source-based policy also covers existing open Three Candles positions without
rewriting settings or historical prices. Exact traded-option price checks remain;
underlying prices never become option fills. MCX fee estimation remains excluded
from the equity fee model rather than inventing a tariff to unblock exits.


### MStock live routing and frozen entry checks

All generic Three Candles entry gates, including the shared retry loop, now use
the immutable server decision's breakout/stop/window, the trusted underlying quote
service, current ATM identity and exact full-size option book. A retracement from
the request's entry snapshot does not invalidate an otherwise still-crossed
breakout. The old raw-LTP snapshot comparison remains for unrelated sources.
Prepared synchronous strategy requests register in-flight ownership before their
TRIGGERED claim becomes visible, so orphan recovery cannot mark active placement
as unknown; crash/unknown-delivery recovery remains conservative and never rearms
historical rejected requests.

MStock primary Type-A script-master responses can omit option tick_size. Before
atomic master replacement, missing NFO/BFO CE/PE ticks may be filled only from the
official Type-B master with identical exchange, instrument token, trading symbol,
underlying name, expiry, strike, lot size and option segment. Explicit Type-A ticks
are preserved. Conflicting/malformed/mismatched alternate rows are not trusted;
failed alternate downloads preserve the previous database master. No tick is
hardcoded or inferred from observed prices. Refreshes run only through the existing
administrator refresh endpoint; the daily MStock instrument-master schedule has
been removed at the user’s request. The Dec2 repair is a one-time manual refresh.

MStock pre-send failures expose bounded stage codes (disabled trading, account/
session, exact contract, quantity, tick/price, product or submission preflight),
never private exception text. Known local failures return without broker retries;
unknown delivery and broker refusal semantics remain distinct. Live order routing
still requires the account's explicit tradingEnabled=true. Enabling an account
does not replay terminal/rejected requests or force strategy evaluation.

Provider references: https://tradingapi.mstock.com/docs/v1/typeA/market-quote-and-instrument/
and https://tradingapi.mstock.com/docs/v1/typeB/market-quote-and-instrument/.
Dec2 read-only saved-session probes verified Type-A blank ticks and exact Type-B
0.05 ticks for NFO64057/64061 andBFO822773.


### Broker-specific provider source restriction (Dec2)

An enabled user configuration `source_broker.<source>.<broker>` with value `false`
excludes that broker from provider fan-out, including explicit/default routing.
Keys use trimmed lower-case source/broker names; for example Saurabh's
`source_broker.awr.mstock=false` blocks AWR for MStock while preserving the existing
user-wide AWR permission for other brokers. Missing overrides inherit existing
routing. A true override does not bypass the user-wide source opt-in.

MStock also checks the override before entry placement, stop-limit placement and
entry modification, covering previously queued requests. Disabled sources return
`MSTOCK_SOURCE_DISABLED` before claiming/sending an entry. Exit placement,
position reconciliation and cancellation are unaffected by this source switch.
Three Candles subscriptions and MStock's overall trading flag remain unchanged.


### MStock fill reconciliation (Dec2)

Broker day-book tags may be singleton arrays. Exact derivative master token,
underlying/expiry/strike/side and quantity validation allow the broker's display
contract names, NSE/BSE exchange aliases and NRML/MARGIN product representation.
Aliases never allow a different token or contract. Unknown acknowledgements are
resolved with a read-only day-book lookup by the durable tag; no POST is replayed.
The existing documented acknowledgement shape remains accepted.

A pending MStock submission is saved before entry chasing/cancellation. Failed
cancellation or persistence after a durable send keeps the request uncertain,
not a terminal no-order rejection. Untracked submissions block a later buy for the
same account/instrument until reconciled. A bounded background scan restores
missing managed trade rows from recent durable submissions and exact broker
identities; it does not place entries. Partial or ambiguous fills remain pending.

Pending-entry recovery checks the position and complete intraday fill lifecycle.
A unique full manual exit is recorded atomically with its entry and broker IDs,
prices and reported order times as `BROKER_MANUAL_CLOSE`; it skips all entry/exit
placement hooks. Decimal gross P&L is retained and app-estimated charges use the
existing calculator. Overlapping fills, non-flat opening balances, missing data,
partial closure and same-second ordering ambiguity stay under reconciliation.
This is order reconciliation, not an instrument-master refresh; the daily master
schedule remains removed.

Provider reference: https://tradingapi.mstock.com/docs/v1/typeA/Orders/ .
