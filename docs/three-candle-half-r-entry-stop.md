# Three Candles spot stop to entry

Opt in future subscriptions with `THREE_CANDLE_ENTRY_STOP_SUBSCRIPTION_IDS` alongside
`THREE_CANDLE_NO_PROGRESS_SUBSCRIPTION_IDS`. The entry-stop allowlist defaults empty.
The persisted `THREE_CANDLE_BE15:` time-exit group retains the choice for each trade.
Production rollout scope: Saurabh NIFTY subscription 194 only; SENSEX 195 paused.

The initial C3 spot SL, original risk R and 1R target remain unchanged. Once a
trusted post-fill spot observation reaches +0.5 original R, store entry as the
active spot stop in `trailingSl`. Never loosen tighter protection. This applies
to every risk size. The ordinary stop claim and broker exit pipeline execute
reversals through entry at the available option price, including gaps.
Spot entry protection does not guarantee zero option P&L or recover charges.

Persisted progress survives restart. Completed spot candles can establish definite
post-fill progress, excluding ambiguous extremes in a partially filled entry bar.
History recovery arms protection now; it never invents a historical exit fill.
The existing aligned 15-minute no-progress exit remains in force, and previously
claimed time, stop or manual exits are preserved. No rest-of-day entry lockout.

Audit event: `SPOT_SL_UPDATE`, reason `THREE_CANDLE_HALF_R_BREAKEVEN` records
original stop/target, old/new active stop and observed progress time. No schema
migration, additional order lifecycle or generic trailing switch is required.
