# UPI Bridge (Android)

Polls your Cloudflare Worker for pending orders, asks Paytm about them, and confirms paid orders
back to the Worker. Runs as a foreground service so it keeps working with the screen off.

## Build the APK without Android Studio
1. Create a new GitHub repository.
2. Upload everything in this folder to the repo root (the `.github` folder, `app`, and the `.gradle.kts` files).
3. Open the repo's **Actions** tab. The "Build APK" run starts by itself (or click Run workflow).
4. When it is green, open the run and download the **app-debug-apk** artifact. Unzip it to get `app-debug.apk`.

## Install and run
1. Copy `app-debug.apk` to the phone and open it (allow "install unknown apps" when asked).
2. In Admin > Merchants > Android UPI Bridge click **Generate secret**.
3. In the app enter the Worker URL and that secret, tap **Allow background running**, then **START BRIDGE**.
4. Tap **Login Paytm Business**. Log in as usual, then open your QR / Profile page once so your UPI ID
   can be read off the screen. Paste your MID (Settings > Profile) and tap **Sync to Worker**.
5. Keep the phone plugged in and on Wi-Fi. On Xiaomi/Oppo/Vivo/Samsung phones also enable
   "Autostart" / "No restrictions" for this app, beyond the in-app battery button.

## How payment checks work, and why they might still fail
Every 3 seconds the app asks the Worker for pending orders, then for each one it opens Paytm's
status endpoint (`securegw.paytm.in/merchant-status/getTxnStatus`) inside a hidden, off-screen
**WebView** - a real Chromium engine, the same one Chrome uses - instead of a plain HTTP request.
If Paytm's firewall (Akamai) was blocking the request purely because it could tell it *wasn't* a
real browser, a WebView may get through where raw HTTP did not.

Two things this does **not** do:
- It does **not** use your Paytm Business login for this check. `business.paytm.com` and
  `securegw.paytm.in` are different domains, so login cookies are never sent between them - the
  login screen exists only to read your UPI ID automatically, nothing more.
- It is **not guaranteed** to get past the firewall. If the app's log still shows "BLOCKED... even
  via the embedded Chrome engine", this endpoint is rejecting this kind of traffic outright, and no
  further client-side trick is likely to help. At that point the two real options are: (1) use
  Paytm's *signed* `/v3/order/status` API, which needs a Merchant Key from Paytm Business >
  Developer Settings and is meant to be called from a server (no phone or bridge needed at all),
  or (2) ask Paytm Business support what they recommend for automated status checks on your account.

## How payments are confirmed now
The app no longer calls Paytm's servers (Paytm answers those with "Access Denied").
Instead it reads the "money received" notification that the Paytm app on this phone shows,
and sends the amount to your Worker. The Worker marks an order paid only if exactly one
pending order has exactly that amount (so keep amounts unique per order).

Setup on the phone: install the app -> tap "Enable payment detection" and allow
notification access -> tap "Login Paytm Business" (UPI ID is auto-detected from the QR and
synced automatically) -> Start Bridge. Keep Paytm app notifications ON.
