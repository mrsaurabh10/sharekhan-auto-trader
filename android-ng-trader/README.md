# Natural Gas Trader for Android

The first release is an administrator-operated Simulator pilot for standard MCX Natural Gas. Select a futures expiry to load the 5-minute or 15-minute chart and the linked option chain. Use one-tap Buy ATM or Add, and close the open lots with a simulated market sell or a resting sell limit.

## Run the pilot

1. Deploy the Spring backend from this branch through the existing deployment flow. The app needs the market-data endpoints under `/api/trades/app-ng` and the pilot extensions to the existing signed-in trade APIs. Apply `src/main/resources/db/postgresql/app-ng.sql` before restarting deployments that manage PostgreSQL schema explicitly. Hibernate creates the same fields in environments using schema update.
2. Enable the existing `app_ng=true` source setting on the intended Simulator account owner. The credential must be active and eligible for automated trading. An explicit `source_broker.app_ng.simulator=false` override blocks routing. Keep other accounts opted out during the pilot.
3. Build with JDK 17, Android SDK 34, and `./gradlew :app:assembleDebug`. Install `app/build/outputs/apk/debug/app-debug.apk`, and sign in with the normal administrator account. The app uses the production HTTPS address. Set the backend’s `APP_APP_NG_REMEMBER_KEY` to a stable deployment secret to enable the Android sign-in cookie. The app encrypts it with Android Keystore and resumes sign-in for up to 90 days, including across server restarts. Signing out removes the saved token. For emulator testing, use a debug build with `-PappNgDebugServerUrl=http://10.0.2.2:8080`.

The current futures quote determines ATM. The server validates the option shown on the button before entry. An add retains the held strike and expiry. Each subscriber gets its own trade records from the existing Simulator adapter. The operator screen groups open lots by exact option contract and totals unrealized P&L before fees across the pilot.

Entry fills use the observed option ask. CMP exits use the observed option bid. A sell limit fills only when a fresh bid reaches its price. The Simulator assumes a full fill at that quote, without modeling available size. If a fill quote is unavailable, the app shows the wait or rejection instead of recording a fill. Limit orders remain on the server if the app disconnects. They can be cancelled from the same screen.

The source path is restricted to Simulator credentials in this build. The existing source configuration is the opt-in control for any later rollout.


## Existing API integration

| Function | Signed-in API |
| --- | --- |
| Futures picker | `GET /api/scripts/raw?exchange=MX&instrument=NATURALGAS` |
| Buy and Add | `POST /admin/trigger-all` with `source: app_ng`, the displayed option, and an action ID |
| Open positions and running P&L | `GET /api/orders/executed?scope=simulator&source=app_ng&status=EXECUTED` |
| Close or cancel a working exit | `POST /api/trades/square-off/{id}` with the action ID and optional price or limit cancellation |

The backend keeps exact-contract validation, persistent retry IDs, grouped exits, the resting Simulator limit monitor, and the linked live futures chart and option ticket quotes. The app groups fills and sums the marked P&L returned by the existing order API. An intentional add has a new action ID and the latest position revision. Transport retries use the original action ID.


The app subscribes to LTP and bid/ask for the exact contract. Open positions retain feed demand while the app is in the background. During the late MCX winter session, that demand keeps the connection open until 23:55 IST. Stale books are re-requested at the feed service’s bounded rate. Add and close continue to require a fresh quote on the appropriate side of the book.
