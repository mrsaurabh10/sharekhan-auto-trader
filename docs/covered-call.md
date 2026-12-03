# Covered Call

Page: `/covered-call`. Linked from the personal portal and admin dashboard.
API: `/api/covered-calls/*`. Requires a signed-in USER or ADMIN; mutations require CSRF.
Users can access only their own broker account. Administrators explicitly select an owned account to manage.

The definition and payoff calculations are broker independent. The first holdings/exposure adapter is Sharekhan, with NSE cash stocks and their exact listed NSE stock calls. Other accounts are displayed as unsupported rather than given fabricated holdings. No separate Simulator holdings or fill engine was introduced.

## Workflow

Select account, existing holding or cash stock, exact call expiry/strike, lots and minimum call premium. Review coverage and prices, then explicitly confirm the call sale. Contract lot size comes from the script master, not a constant. Quantities are lots on the call form and shares on the delivery-purchase form.

When shares are missing, review and confirm a separate stock BUY with a maximum price. There is no automatic call sale. Coverage combines unencumbered settled and broker-available receivable holdings with verified net delivery purchases, counted once verified against broker positions and today’s filled orders. Unfilled orders and intraday/financed positions do not count. Pending purchase submissions prevent duplicate buys.

The backend serializes reservation creation with a database lock on the broker account and a unique submission key. The reservation and dispatch claim commit before execution. Unknown outcomes retain the reservation and must be reconciled; HTTP retries cannot submit the same key twice. A restart does not free shares. Definitive no-order admission failures and confirmed closed calls can release reservations; ambiguous failures cannot.

Holdings checks use the account-scoped saved Sharekhan session and validate response customer identity. Holding coverage is bounded by unencumbered DP plus receivable quantity and broker available quantity, with trading allowed. Pool shares are excluded. Duplicate or malformed holdings fail closed. Existing broker same-stock sell orders and short calls must reconcile with known app orders/positions; unrecognized exposure payloads block sale. The strict position parser expects account identity, stock symbol, exchange, scrip code and `netQty`; authenticated read-only probes verified the holdings row schema and the exact `no_records` empty sentinel on 2026-12-02. Live delivery positions were verified later on 2026-12-02; Sharekhan can return cash scripCode=0, so positive delivery quantities additionally require exact cash-master and filled-order identity.

Orders use the standard TradeExecutionService request, entry, fill, persistence and square-off pipeline. Final admission rechecks reservation, account trading permission, eligible holdings, the exact contract and the user's limit. Sharekhan covered calls use INVESTMENT for SELL and BUY-back, with no unscoped token fallback. Each covered-call or stock-buy submission makes at most one SDK placement attempt. Generic entry chasing cannot modify the reviewed limit; exit modifications remain in the normal buyback workflow. No new live session, broker trading activation or order was performed during development.

## P&L and expiry

Preview shows hypothetical expiry P&L at the requested limit premium, allocated shares' verified average cost, capped upside and expiry breakeven. Position combined gross P&L uses confirmed actual entry fill price, fresh stock bid and option ask (or confirmed call buyback price). Unconfirmed/partial fills, missing cost or missing fresh prices withhold combined P&L. It excludes charges, taxes and dividends; it is not net profit or an executable fill guarantee.

No automatic expiry exit, rollover or physical-delivery consent workflow is added. Reviewed whole-position closure is described below. The page explains that settlement or broker square-off follows the broker's rules if calls remain open. Sharekhan physical-settlement charges and delivery authorisation requirements are not assumed. Buying back the call uses the existing owned-trade square-off endpoint; shares remain held. Contract/quantity editing through the generic execution-edit endpoint is blocked for these reserved positions.

## Validation and rollout

Unit tests cover holdings, account isolation, source spoofing, call identity, quantity/tick validation, duplicate submissions, unknown outcomes, buy-before-sell, final order admission, broker conflicts and payoff arithmetic. MVC tests render both roles and verify authentication/CSRF. JPA tests verify restart persistence and submission-key uniqueness. Browser checks use mocked data only, for existing/insufficient/zero holdings, explicit confirmation, a single stock purchase, and no automatic call sale, on desktop and mobile.

Production rollout is documented in the project handoff. Hibernate's existing ddl-auto update setting creates the new `covered_call_position` table when deployed. An explicit PostgreSQL schema is supplied separately for controlled deployments. Before holding a call through expiry, confirm Sharekhan settlement requirements. Nonempty broker exposure rows retain strict field/account validation. Do not test by placing real trades.

Public API schema sources checked on 2026-12-02:
- https://www.sharekhan.com/trading-api/documentation/holdings-and-limits
- https://www.sharekhan.com/trading-api/documentation/overview (Holdings and daily orders documentation payloads)

## Live quote display (2026-12-02)

Selecting a stock starts the stock LTP display; selecting an exact call adds its LTP, actual contract lot size, gross premium per lot at LTP, gross premium per lot at the sell bid and gross bid premium for all selected lots. The authenticated GET `/api/covered-calls/quotes` is independent of holdings/account checks and does not require clicking order review. Responses are not cached. LTP is never substituted with the bid or ask.

The visible page polls once every three seconds with a single active request, cancels old-selection requests, discards late responses and pauses while hidden or closed. Order limits are never overwritten by quote updates. Prices older than five seconds are marked stale; stale bid premiums are withheld. Insufficient displayed bid size is labelled indicative. Page-owned full feeds expire after polling stops and release only their named owner, preserving strategy and other page consumers. No order, position, subscription configuration or login is created by this endpoint.

Live verification found that Sharekhan option updates can be sparse. When its LTP or book ages out, the display uses the existing read-only Shoonya exact-contract GetQuotes service, throttled per contract. Returned symbol/token/exchange, provider snapshot time and receipt time must all validate. Fresh snapshot observation time is kept separate from the last price-change time; no cached timestamp is rewritten and no synthetic bid/ask is created from LTP. Unavailable or malformed fallback quotes remain stale.

Stock-purchase review quotes use the exact NSE cash book fallback when the primary stream is unavailable, retaining identity and quote freshness checks. Those display checks do not gate a confirmed resting limit order. A pre-placement rejection reports that no order was submitted; position history includes the request reason. Such failures are never retried automatically.

Order status refreshes every five seconds while the page is visible, independently of quote polling. Confirmed stock fills show EXECUTED, broker order ID and actual fill price while separately indicating pending settlement eligibility. Background status updates preserve selections and reviewed order limits; they never place orders.

Coverage combines unencumbered DP and receivable shares capped by the broker's available quantity. Pending settlement remains visible in inventory, preview and confirmation. Today's exact INVESTMENT cash fills may add coverage after deducting overlap with receivables already counted. Ambiguous overlap is counted once; separately reported broker quantity can verify additional shares. Account, stock, product, position and filled-order identities must match. Intraday, financed, pledged and pool quantities do not supply additional coverage. Partial fills contribute only confirmed quantities. Final submission rechecks availability, reservations and existing same-stock sells.

Manual covered-call stock buys and call sells are resting DAY limit orders. Final admission validates owned shares, reservations, account permission and exact contract/quantity/limit; it does not require a live quote, executable bid/ask or full displayed depth. Sharekhan receives the confirmed limit unchanged. The normal broker status poller tracks pending/partial/full outcomes; entry chasing is disabled for these orders. An older rejected request is never replayed automatically. Indicative quote freshness continues to control displayed premium estimates, independently of submitting a reviewed limit order.


## Reviewed close-both workflow

An owned, fully filled call position offers **Close both · review limits**. Review the exact allocated stock quantity, verified stock basis/call entry premium, indicative combined gross P&L, maximum call-buyback price and minimum stock-sell price. Changing either input invalidates the price review. The confirmation is bound to the current owned position, quantities, fill state, approval date and prices. Gross P&L is before charges; unknown cost or stale quotes are shown as unavailable, not fabricated. An already-confirmed call closure instead offers **Review sale of allocated shares**, uses its actual buyback price and never buys the call again.

Approval creates one durable `covered_call_close_job` for the allocation. Separate committed, account-serialized leg claims precede any SDK placement. Both orders are NORMAL/GFD/INVESTMENT with `afterHour=N`, the exact approved price and allocated share quantity; neither limit is chased. The call buyback is submitted first. Its exact account/contract/side/quantity/limit and full fill must reconcile with the broker, including the aggregate same-contract app ledger, before a stock sale can be claimed. Partial buyback fills never unlock a stock sell. Broker-position update lag is observed without issuing extra orders.

The parent allocation remains reserved while the call is closed and its stock sale is pending. Normal reservation release uses an atomic database condition so a concurrent positions refresh cannot release this reservation. Existing generic exits/repricing/pollers cannot compete with a combined-exit-owned leg. A cancelled, rejected, partial or unknown leg is visible with its filled and remaining units, broker order ID, approved limit and actual average fill. Lost acknowledgements or abandoned claims are never automatically replayed. Known order IDs continue read-only reconciliation; an uncertain outcome does not authorize another order. The UI reports **Both legs closed** only after both full fills, showing actual combined gross P&L. While stock remains, it shows realised gross so far and the estimated combined outcome using actual fills plus remaining quantities at their reviewed limits.

This is a real inventory-disposal workflow, not a synthetic short-stock trade. Stock disposal orders/fills are persisted in the close job. If an exact, unambiguous app stock-acquisition trade matches the allocation, its normal exit fields/P&L are also updated on full stock execution. Imported holdings do not receive fabricated entry fills. Ambiguous or larger acquisition records are not rewritten; real current eligibility and other reservations still gate every stock sell. Generic stock exits are blocked if shares are unavailable or allocated to calls.

Automation uses the covered stock's ordinary cash continuous window, weekdays **09:15–15:15 IST**, with broker exchange validation still applying (including holidays). It intentionally does not route CAS, post-close or AMO orders. The call and stock are separate orders and their fills are not atomic. If the call fills after the stock window closes, the job remains **Call closed · shares still open**, with no stock order sent. A fresh next-session review/confirmation is required. Approval never silently rolls over to the next day. A **Pause follow-up stock sale** control does not cancel an existing buyback; it observes that order's outcome and prevents a later automatic stock sell. Once the call is confirmed closed, pausing releases the allocation; resuming must revalidate it. Existing partial/cancelled or delivery-uncertain broker orders require review rather than blind replacement.

Persistence is additive: `covered_call_position` gains nullable `close_job_id` and `close_stock_pending boolean not null default false`; the new versioned job table has a unique position identity plus state/account indexes. Existing rows do not create approvals. At first deployment, verify the job table is empty and all prior allocations have the default false flag. Rollback to a pre-feature runtime is safe only when no active combined exits remain; otherwise pause/reconcile existing broker orders first because older runtimes do not understand these claims. Retain current and verified rollback images/configuration.

Authoritative session references: https://www.nseindia.in/static/products-services/closing-auction-session and https://www.sharekhan.com/financial-blog/blogs/closing-auction-session-cas-explained-a-comprehensive-guide .

After-market prices: the page displays the most recent identity-verified stock and
exact-call LTP with its date/time, including a dated REST snapshot when a restarted
WebSocket cache is empty. Outside the quote session it labels these as market
closed / last available, and still shows LTP × lot size as an indicative reference.
An old snapshot or a newly retrieved closing price does not become a live quote:
collectible bid premiums, depth eligibility and executable bid/ask P&L remain
withheld. The close review also shows both LTP references. Read failures retain a
previously verified price without advancing its timestamp. Provider polling is
throttled to once per 30 seconds per contract outside the quote session; page
refresh checks continue automatically. No credential refresh or order is triggered.

Verified LTP and its original timestamp are also saved in
`covered_call_last_quote`, keyed by the full exact instrument identity. Restored
prices are reference-only even if recently saved; no bid/ask or execution
freshness is restored. This survives application restarts and expired market-data
sessions. A restart cannot recover prices that were never saved: reconnect the
market-data session once to obtain a missing quote. The page never automatically
logs in, refreshes credentials or substitutes a trade fill for LTP.


The holdings API also exposes the broker's separate Receivable, Pool, Investment,
Available Quantity, encumbered quantity and trading-allowed fields. The page shows
receivable shares as awaiting settlement alongside covered-call eligibility.
The categories remain separate. Coverage includes eligible DP and receivable
quantities; current-day positions can overlap them and are not blindly added. A zero eligible quantity does
not by itself mean the broker reports zero shares in all categories.
