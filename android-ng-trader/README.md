# Quick Trader for Android 0.3.0

The first page lists NIFTY 50 Spot, BANK NIFTY Spot, SENSEX Spot and MCX Natural Gas Futures. Tap a card to open the chart. Expand the header to edit the four date shortcuts per instrument. The index chart and ATM use the spot reference. Natural Gas uses a futures chart and its matched option expiry. The index dates come from listed CE/PE contracts. The existing Natural Gas mapping excludes expiry-day options.

| Source setting | Chart | Option segment |
| --- | --- | --- |
| app_nifty | NC NIFTY 20000 | NF NIFTY |
| app_banknifty | NC NiftyBank 26009 | NF BANKNIFTY |
| app_sensex | BC SENSEX 999901 | BF SENSEX |
| app_ng | MX NATURALGAS futures | MX NATURALGAS |

Sources require an explicit enabled user setting. The existing per-broker overrides can narrow an enabled source. For example, to restrict a user to Simulator, set source_broker.app_nifty.sharekhan=false before enabling app_nifty=true. A missing broker override defaults to allowed. The Quick Trade buttons fan out to eligible enabled Simulator and Sharekhan accounts. Add Lots, Close and Cancel Limit target one account and contract. A working limit blocks adds until cancellation.

The existing signed-in admin API serves GET /api/trades/app-ng/instruments. The authenticated WebSocket /api/trades/app-ng/stream accepts futureId=0 for dashboard quotes. For an index chart use its spot ID, minutes=5 or 15 and the selected ISO option expiry. The day-change baseline is the last available prior-session five-minute close from Sharekhan history. Unavailable changes display a dash. An older server returning 404 for the instrument list supports only the legacy Natural Gas view.

Buy and Add use /admin/trigger-all with the displayed contract, source and persistent action ID. Close and Cancel use /api/trades/square-off/{id}. Closed trades are synchronized by source from /api/orders/executed and cached in Android SQLite by signed-in user, source, date, owner and broker. No new schema or account activation is required on an existing app_ng installation.

Build with JDK 17, Android SDK 34 and ./gradlew :app:assembleDebug :app:lintDebug. The standard build uses the configured HTTPS server and the existing package. For an isolated emulator test only, -PappNgDebugServerUrl=http://10.0.2.2:18765 creates a separate .preview package.
