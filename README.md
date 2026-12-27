# Universal Restaurant POS (Windows PC Master + Android Staff App + Guest QR Ordering)

A **100% offline-first, multi-device restaurant POS system** built for any Windows computer, any Wi-Fi network, and any number of Android phones — with **zero monthly fees**, **zero external database setup**, and **built-in guest QR table & parcel ordering**.

All restaurant details (name, tagline, address, phone, GSTIN, FSSAI, GST rates, UPI ID, guest Wi-Fi SSID/password, QR base URL, menu, categories, prices, tables, cabins, and staff) are **fully editable inside PC Master → Sync & Settings**. No personal details or payment IDs are hardcoded.

---

## Features

- **Windows PC Master Desktop App (`pc-master/`)** — .NET 8 + Kestrel HTTP Sync Server + WebView2 UI + System Tray + universal ESC/POS thermal printing (**USB RAW**, **Bluetooth/Serial COM**, **LAN/Wi-Fi TCP 9100**, `58mm`/`76mm`/`80mm` + RJ11 cash drawer kick).
- **Standalone Android Master Control App (`android-master/`)** — **PC-free setup!** Run the Master Sync & QR Server, Offline/Online ecosystem switch, Razorpay/payment keys, OTP/TOTP security, menu/table control, QR order popup, and BT / USB-OTG / TCP-9100 thermal printing directly from an Android tablet or phone.
- **Android Staff POS App (`android-pos/`)** — Kotlin + Jetpack Compose, passwordless staff sign-in, **Bluetooth + LAN/Wi-Fi TCP-9100** thermal printing, optional `X-BM-Sync-Key` header for Online mode, adaptive text scaling, instant sync queue, collapsible Floor sections, and webpage-style `₹Price | + ADD → − qty +` billing rows.
- **Offline ↔ Online Ecosystem Switch** — Run 100% offline on local Wi-Fi (zero API keys needed), or switch to **Online** mode with strict validation enforcing HTTPS Public Domain / Cloudflare Tunnel URL, `>= 16`-char Sync API Key, and any enabled payment/OTP secrets.
- **Online Payments (`pc-master/CloudServices.cs` & `android-master/CloudAdapters.kt`)** — Built-in **Razorpay** order creation, timing-safe HMAC-SHA256 checkout & webhook verification (`POST /api/webhooks/razorpay`), plus Cashfree / PhonePe / Stripe / Direct UPI configuration with redacted secret handling (`has*` booleans — secrets are never echoed back).
- **OTP & TOTP 2FA Verification** — RFC 6238 **TOTP** (Google Authenticator / Authy, works offline!) plus online SMS/Webhook adapters (**MSG91, Twilio, Fast2SMS, HTTPS Webhook**). Protects **Admin Login**, **QR Orders**, and **Domain Access** with salted SHA-256 hash storage, TTL, single-use codes, `5`-attempt lockout, and `HttpOnly; SameSite=Strict` session cookies.
- **Server-Authoritative Unique Token & Bill Numbers** — Immediate sync on every order, running bill, parcel, token, table, cabin, and QR action with automatic collision resolution across offline/concurrent phones.
- **Guest QR Ordering Webpage (`pc-master/wwwroot/order.html`)** — Offline mobile-first ordering for Tables, Cabins, and Parcel/Takeaway with a **Name + `+91` Mobile Verification Wall**, optional OTP step, on-demand Razorpay/UPI checkout, wrapped non-clipping category chips, live menu auto-refresh, and **strict server isolation**.
- **Daily Expenses, Staff Attendance & Monthly Salary Ledger, Cabin Bookings, Prepaid Tokens, Parcel Paid/COD toggle, and Calendar-Month / Calendar-Year Ledgers with CSV Exports.**
- **Cloudflare Tunnel / Custom Domain QR Ordering** — Optional Cloudflare Tunnel / reverse-proxy support: in **Offline** mode exposes only `GET /ping` & `POST /sync`; in **Online** mode with Public QR enabled exposes `/order`, `/api/public/*`, and `/api/webhooks/*` while keeping all Staff/Admin POS routes strictly `403 Forbidden`.

---

## Quick Start (Any PC & Any Wi-Fi)

### 1. Build & Run PC Master (`pc-master/`)
**Prerequisites:** [.NET 8 SDK](https://dotnet.microsoft.com/download/dotnet/8.0) on Windows 10/11 (WebView2 Runtime is built into Windows 11).

```powershell
cd pc-master
dotnet build -c Release
dotnet run -c Release
```

Or publish a single self-contained `.exe`:
```powershell
dotnet publish UniversalPos.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true -o .\publish
```

> To allow Android phones on your Wi-Fi to reach port `8080`, run `Allow-WiFi-Port-8080.bat` as Administrator.

### 2. Configure Your Restaurant in Master Server
1. Open PC Master and sign in as **Admin** (default password is defined in `Models.cs` — **change it immediately** inside **Sync & Settings**).
2. Enter your **Restaurant Name, Address, Phone, FSSAI, GSTIN, GST toggle, UPI ID, Guest Wi-Fi SSID/Password, and QR Base URL** (use the auto-detected Wi-Fi IP shown on the **Sync & Settings** screen, e.g. `http://192.168.1.X:8080`).
3. Customize **Tables / Cabins / Outdoor**, **Menu Categories & Items**, and click **`↑ Push to Phones`** / **`↑ Update QR Webpage`**.

### 3. Build & Connect Android Staff POS (`android-pos/`)
**Prerequisites:** Android Studio / JDK 17 + Android SDK 36.

```powershell
cd android-pos
.\gradlew.bat :app:assembleRelease
```

Install the generated APK (`app\build\outputs\apk\release\app-release.apk`) on any staff Android phone, enter the staff name, open **Menu → Settings**, and paste your PC Master Wi-Fi URL (or 4G/5G Cloudflare tunnel URL).

---

## Security Highlights
- Loopback-only PC Master POS & Admin API; non-loopback LAN clients can only access `/ping`, `/sync`, `/order`, and `/api/public/*`.
- Public Cloudflare tunnel allows only `GET /ping` and `POST /sync`.
- Admin login brute-force lockout (`8 fails / 60s → 429`), `HttpOnly; SameSite=Strict` CSPRNG session cookies, server-side RBAC on all admin routes.
- Raw wire-target path-traversal blocking (`..`, `%2e`, `%2f`, `%5c`, `//`), global `nosniff` / `DENY` / `no-referrer` headers, strict `16 KB` cap on guest QR endpoints, CSV formula injection neutralization, bounded thread pool (`8`) and `4 MB` payload cap on Android peer-to-peer sync.
- Resilient atomic `db.json` saves with unique temp files and retry backoff for Windows antivirus/indexer locks.

---

## Online Ecosystem Setup (Optional)
1. In **PC Master → Sync & Settings → Ecosystem Mode**, switch to **Online (Cloudflare / Domain + Keys)** and configure:
   - **Public Domain / Cloudflare HTTPS URL** (e.g. `https://order.example.com`) and optional comma-separated **Allowed Custom Domains**.
   - **Sync API Key** (`>= 16` chars — click **Generate Key**, then paste the same key into Android POS → Settings → **Sync API Key**).
   - **Allow Public QR Orders** checkbox if guests should order over Cloudflare/your custom domain (all Admin/POS endpoints remain blocked `403`).
2. **Online Payment (Razorpay / Other):** Enable **Online Payment**, pick your provider (`razorpay`, `cashfree`, `phonepe`, `stripe`, or `upi`), paste **Key ID**, **Key Secret**, and optional **Webhook Secret**. Point Razorpay webhooks to `https://your-domain/api/webhooks/razorpay`.
3. **OTP / 2FA Layer:** Enable **OTP**, choose **TOTP** (click **Generate TOTP Secret** and add to Google Authenticator / Authy) or an online SMS/Webhook provider (**MSG91**, **Twilio**, **Fast2SMS**, **HTTPS Webhook**), and tick **Admin Login**, **QR Orders**, and/or **Domain Access**.
4. **Universal Thermal Printer:** Pick **USB RAW** (Windows spooler), **Bluetooth / Serial COM**, or **LAN / Wi-Fi TCP 9100** (enter printer IP & port, works across PC Master, Android Staff POS, and Android Master Control), choose `58mm` / `76mm` / `80mm`, and toggle **Kick RJ11 Cash Drawer** if attached.

> **Secret Hygiene:** `KeySecret`, `WebhookSecret`, `Otp.ApiKey`, `Otp.TotpSecret`, and `SyncApiKey` are never returned by the API (only `has*` booleans). Leave secret boxes blank when editing unrelated settings to keep saved secrets intact.

---

## Project Layout
```
Universal-Restaurant-POS-GitHub/
├── pc-master/          # Windows .NET 8 Master POS, Sync Server, CloudServices, ESC/POS printer & web UI
│   ├── wwwroot/        # Desktop UI (index.html, master.js, master.css), KDS (kitchen.html) & Guest QR (order.html)
│   └── ...             # Program.cs, DataStore.cs, Models.cs, CloudServices.cs, AdvancedFeatures.cs, EscPosPrinter.cs
├── linux-master/       # Cross-platform headless Linux Master Server (x64 & arm64/Raspberry Pi + systemd unit)
├── ios-master/         # Native SwiftUI iOS/iPadOS Master Control app (CryptoKit + NWListener + TCP-9100 + XcodeGen)
├── android-master/     # Standalone PC-free Android Master Control app (BT / USB-OTG / TCP-9100)
├── android-pos/        # Kotlin + Jetpack Compose Android Staff POS app (BT / TCP-9100 + Sync Key)
├── .github/workflows/  # Automated CI building Linux (x64/arm64) & iOS Simulator app on macos-latest
├── .gitignore
├── LICENSE
└── README.md
```

### Linux Master Server (`linux-master/`)
```bash
tar -xzf UniversalPos-Master-linux-x64.tar.gz -C /opt/universalpos
/opt/universalpos/Start-UniversalPos-Linux.sh
```
For auto-start on boot, copy `universalpos.service` to `/etc/systemd/system/` and run `sudo systemctl enable --now universalpos`.

### iOS Master Control App (`ios-master/`)
Apple requires **macOS + Xcode** to compile & sign native iOS binaries.
- Either download the auto-built artifact from **GitHub Actions → `Build Linux & iOS Master`**, **or**
- On a Mac: `cd ios-master && brew install xcodegen && xcodegen generate && open UniversalPosMaster.xcodeproj`.
- You can also use **Safari → Add to Home Screen** on the Master Server's web UI (`/`, `/kitchen`, `/order`) on any iPhone/iPad right away.
