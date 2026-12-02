# Covered Call

Page: `/covered-call`. Linked from the personal portal and admin dashboard.
API: `/api/covered-calls/*`. Requires a signed-in USER or ADMIN; mutations require CSRF.
Users can access only their own broker account. Administrators explicitly select an owned account to manage.

The definition and payoff calculations are broker independent. The first holdings/exposure adapter is Sharekhan, with NSE cash stocks and their exact listed NSE stock calls. Other accounts are displayed as unsupported rather than given fabricated holdings. No separate Simulator holdings or fill engine was introduced.

## Workflow

Select account, existing holding or cash stock, exact call expiry/strike, lots and minimum call premium. Review coverage and prices, then explicitly confirm the call sale. Contract lot size comes from the script master, not a constant. Quantities are lots on the call form and shares on the delivery-purchase form.

When shares are missing, review and confirm a separate stock BUY with a maximum price. There is no automatic call sale. Coverage combines eligible settled holdings with confirmed net delivery purchases verified against broker positions and today’s filled orders. Unfilled orders and intraday/financed positions do not count. Pending purchase submissions prevent duplicate buys.

The backend serializes reservation creation with a database lock on the broker account and a unique submission key. The reservation and dispatch claim commit before execution. Unknown outcomes retain the reservation and must be reconciled; HTTP retries cannot submit the same key twice. A restart does not free shares. Definitive no-order admission failures and confirmed closed calls can release reservations; ambiguous failures cannot.

Holdings checks use the account-scoped saved Sharekhan session and validate response customer identity. Eligible quantity is conservatively bounded by settled DP quantity, available quantity, and encumbered quantities. Duplicate or malformed holdings fail closed. Existing broker same-stock sell orders and short calls must reconcile with known app orders/positions; unrecognized exposure payloads block sale. The strict position parser expects account identity, stock symbol, exchange, scrip code and `netQty`; authenticated read-only probes verified the holdings row schema and the exact `no_records` empty sentinel on 2026-12-02. Live delivery positions were verified later on 2026-12-02; Sharekhan can return cash scripCode=0, so positive delivery quantities additionally require exact cash-master and filled-order identity.

Orders use the standard TradeExecutionService request, entry, fill, persistence and square-off pipeline. Final admission rechecks reservation, account trading permission, eligible holdings, the exact contract and the user's limit. Sharekhan covered calls use INVESTMENT for SELL and BUY-back, with no unscoped token fallback. Each covered-call or stock-buy submission makes at most one SDK placement attempt. Generic entry chasing cannot modify the reviewed limit; exit modifications remain in the normal buyback workflow. No new live session, broker trading activation or order was performed during development.

## P&L and expiry

Preview shows hypothetical expiry P&L at the requested limit premium, allocated shares' verified average cost, capped upside and expiry breakeven. Position combined gross P&L uses confirmed actual entry fill price, fresh stock bid and option ask (or confirmed call buyback price). Unconfirmed/partial fills, missing cost or missing fresh prices withhold combined P&L. It excludes charges, taxes and dividends; it is not net profit or an executable fill guarantee.

No automatic expiry exit, rollover, whole-position close, or physical-delivery consent workflow is added. The page explains that settlement or broker square-off follows the broker's rules if calls remain open. Sharekhan physical-settlement charges and delivery authorisation requirements are not assumed. Buying back the call uses the existing owned-trade square-off endpoint; shares remain held. Contract/quantity editing through the generic execution-edit endpoint is blocked for these reserved positions.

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

Coverage now combines unencumbered settled shares with today's net INVESTMENT cash buys. Position/account/symbol/product quantities must agree with today's exact stock-code executed broker orders. Positions reporting scripCode=0 are accepted only when that identity is resolved from the NSE cash master and independently verified by those filled orders. Opening/DP/receivable balances are never added a second time; intraday/financed products and unfilled quantities do not count. Partial fills contribute only their confirmed quantity. Fill status and pending settlement remain distinct. This replaces the initial settled-only restriction; the final submission still rechecks delivery coverage and existing same-stock sells.

Manual covered-call stock buys and call sells are resting DAY limit orders. Final admission validates owned shares, reservations, account permission and exact contract/quantity/limit; it does not require a live quote, executable bid/ask or full displayed depth. Sharekhan receives the confirmed limit unchanged. The normal broker status poller tracks pending/partial/full outcomes; entry chasing is disabled for these orders. An older rejected request is never replayed automatically. Indicative quote freshness continues to control displayed premium estimates, independently of submitting a reviewed limit order.
