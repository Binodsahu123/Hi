# Product Requirements Document (PRD): Swift Browser — Dynamic VPN Gate Integration & `:vpn-engine` Production Upgrade

**Project:** Swift Browser (Multi-Module Android Application)  
**Target Module:** `:vpn-engine` (plus integration hooks in `:app` and `:browser-engine`)  
**Status:** Audited & Ready for Implementation  
**Last Updated:** 2026-11-29  

---

## Executive Summary

Swift Browser already contains a **33-file `:vpn-engine` module** (`30` Kotlin source files, `build.gradle.kts`, `AndroidManifest.xml`, and `consumer-rules.pro`) with a clean multi-layer package structure (`api/`, `data/model/`, `data/provider/`, `domain/`, `presentation/`, `presentation/ui/`, `service/`), a 13-state `VpnStateManager`, Jetpack Compose dashboards (`VpnEngineScreen`, `ServerSelectorScreen`, `VpnSettingsScreen`), and live integration hooks in `:app` (`BrowserApplication`, `BrowserScreen`).

However, a full source-code audit confirms that **the current `:vpn-engine` operates purely as a local-loopback simulation**. Core components (`VpnGateProvider`, `VpnServerManager`, `SwiftVpnService`, `VpnViewModel`, and `VpnEngineScreen`) suffer from disconnected domain managers, simulated metrics, missing OpenVPN native execution, and critical functional bugs (such as random UUID server IDs breaking favorites, `"Korea, Republic of"` CSV column shifting, invalid `-1` ping sorting first in `getFastestServer()`, fake `185.12.x.y` IP generation on Compose recomposition, and the primary CTA button showing red `"DISCONNECT"` in initial `IDLE`/`READY` states).

This PRD documents:
1. **Complete Code-Level Audit of Existing `:vpn-engine` (All 33 Files Verified)** — separating reusable foundations from broken/mocked layers.
2. **Production Architecture & Requirements for Dynamic VPN Gate Integration** — upgrading `:vpn-engine` in-place (reusing existing classes rather than duplicating them) into a fast, leak-free, auto-failing-over **Dynamic VPN Gate Engine** tailored specifically for Swift Browser.

---

## Part 1: Complete Audit of Existing `:vpn-engine` Module

### 1.1 Gradle, Manifest & Cross-Module Wiring

| File | Current State & Exact Findings | Gap / Action Required |
|---|---|---|
| `vpn-engine/build.gradle.kts` | Contains Jetpack Compose, `lifecycle`, and `core-ktx` dependencies **only**. No HTTP client (OkHttp), no persistence (Room / DataStore), no `WorkManager`, and **no OpenVPN/WireGuard native VPN library**. | Add OkHttp, Room + KSP, DataStore Preferences, WorkManager, and `ics-openvpn` / OpenVPN core AAR (plus unit-test deps). |
| `vpn-engine/consumer-rules.pro` | Completely **empty (0 bytes)**. | Add keep rules for JNI bridges, OpenVPN callbacks, Room entities, and `VpnEngineProvider`. |
| `vpn-engine/src/main/AndroidManifest.xml` | Declares `.VpnEngineActivity` (`exported=true`) and `.service.SwiftVpnService` (`android.permission.BIND_VPN_SERVICE`, `exported=false`, `android.net.VpnService` intent-filter). Also verified via `app/src/main/AndroidManifest.xml` manifest merge. | Missing Android 14+ (API 34+) `android:foregroundServiceType="specialUse"` + `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" .../>` on `SwiftVpnService`. Consider `exported=false` on `.VpnEngineActivity` unless external deep-links require export. |
| `:app` Callers (`BrowserApplication.kt:230`, `BrowserScreen.kt:79-80, 1885`) | `BrowserApplication` calls `VpnEngineProvider.api.init(this@BrowserApplication)`. `BrowserScreen` overflow menu launches `VpnEngineProvider.api.launchVpnUi(context)`. | Clean boundary! Extend `VpnEngineApi` to expose verified exit IP/country, Browser-Only tunnel status, and quick-toggle without breaking callers. |

---

### 1.2 Full Layer-by-Layer Audit (30 Kotlin Source Files)

#### A. DI & Entry (`VpnEngineDependencyContainer.kt`, `VpnEngineActivity.kt`, `api/VpnEngineApi.kt`)
- **Critical Structural Defect (`VpnEngineDependencyContainer.kt` vs `VpnEngineActivity.kt`):**
  - `VpnEngineDependencyContainer.kt` contains ONLY a 1-line comment placeholder: `// Need to add this property if it doesn't exist`.
  - The actual `object VpnEngineDependencyContainer` is defined inside `VpnEngineActivity.kt`, manually wiring `VpnGateProvider`, `VpnServerManager`, `VpnStateManager`, `ProviderManager`, `VpnAccountManager`, `VpnDownloadManager`, `VpnProfileValidator`, lazy Context-based `BatteryOptimizer`, `NetworkChangeDetector`, `SmartAlertManager`, `VpnBackupManager`, `VpnDiagnosticsManager`, `AiVpnAssistant`, `SmartAutoSwitchManager`, and `DnsManager`.
- **Service Start & Permission Race Bug (`VpnEngineActivity.kt:76-82`):**
  - `vpnPermissionLauncher` checks `viewModel.uiState.value.connectedServerId` *after* calling `setConnectionState(CONNECTING, serverId)`, then calls `startService(...)` (not `ContextCompat.startForegroundService`). Calling `startService` while app transitions or backgrounded risks `ForegroundServiceStartNotAllowedException` / `IllegalStateException` on API 26+, and relies on implicit `connectedServerId` instead of an explicit `pendingServerId`.
- **`VpnEngineApi.kt`:** Clean facade (`VpnEngineProvider.api`) exposing `connectionState: StateFlow<VpnConnectionState>`, `init`, `launchVpnUi`, and `isConnected()`.

#### B. Data Models (`data/model/*`)
- **`VpnServer.kt`:** Defines `VpnServer`, `VpnProtocol` (`WIREGUARD, OPENVPN, IKEV2, CUSTOM`), and `VpnProvider`.
  - *Gap:* Lacks dedicated `remoteIp`, `remotePort`, `transportProto` (`TCP`/`UDP`), `countryShort`, `uptimeMs`, `totalUsers`, `smartScore`, `livePingMs`, `verifiedAt`, and failure/blacklist fields. Currently forces `VpnGateProvider` to overload `city = ip`.
- **`VpnProfile.kt`:** Models imported `.ovpn`/`.conf` profiles.
- **`VpnConnectionMode.kt`:** Enum `NORMAL, GAMING, STREAMING, PRIVACY, BATTERY_SAVER, MAXIMUM_SPEED` exists, but is **not wired to ranking logic, UI, or tunnel behavior**.

#### C. Providers & Protocol Adapters (`data/provider/*`)
- **`ServerProviderLayer.kt`:** Interface `ServerProviderLayer` + unused `MockServerProvider` (hardcoded ProtonVPN/Windscribe/Premium).
- **`VpnGateProvider.kt` (Critical Bugs Observed):**
  1. Single HTTP endpoint `http://www.vpngate.net/api/iphone/` (`HttpURLConnection`, 10s timeouts) — no HTTPS, no mirrors, no GitHub/CDN fallback, no local cache.
  2. Naive CSV splitting (`line.split(",")`) breaks on quoted country names containing commas (e.g., `"Korea, Republic of"`), shifting columns and corrupting `parts[14]` (`openVpnConfigBase64`).
  3. Assigns random `id = UUID.randomUUID().toString()` on every fetch — destroys favorites, recents, active server lookups, and server health history on every refresh!
  4. Maps unparseable ping to `-1` (`parts[3].toIntOrNull() ?: -1`).
  5. Writes raw IP into `city = ip`; never decodes Base64 `.ovpn` upfront to extract actual `remote <ip> <port>` and `proto`.
- **`OpenVpnAdapter.kt`:** Parses `.ovpn` text locally, but `connect` is a mock (`delay(800); return true`).
- **`WireGuardAdapter.kt`:** Parses `.conf` text locally, but `connect` is a mock (`delay(300); return true`).
- **`ProviderImplementations.kt`:** `MockWireguardProvider` (2 mock servers US/UK, `delay(1000)`).

#### D. Domain Managers (`domain/*`)
| Class / File | Observed Implementation | Status |
|---|---|---|
| `VpnServerManager.kt` | Holds in-memory `_servers`, `_isRefreshing`, `_lastUpdated`, `_refreshError`, `_favoriteServerIds`, `_recentServerIds`; calls `VpnGateProvider`; includes artificial `delay(800)` on refresh. **`getFastestServer()` calls `minByOrNull { it.ping }`**, causing broken `ping = -1` servers to rank #1! Zero Room/DataStore persistence. | **Partial / Buggy** |
| `VpnStateManager.kt` | Well-structured 13-state FSM (`VpnConnectionState`: `IDLE, PERMISSION, IMPORTING, PARSING, READY, CONNECTING, AUTHENTICATING, TUNNEL_READY, CONNECTED, DISCONNECTING, DISCONNECTED, RECOVERING, FAILED`) plus `VpnSettings`, `VpnTrafficStats`, `VpnLogEntry` (capped 200), `VpnSessionStats`, `VpnHealthStats`, `VpnSecurityStatus`, `AiRecommendation`. | **Strong Foundation (In-Memory Only)** |
| `ProviderManager.kt` | Adapter registry & `_profiles` flow. | **Partial** |
| `VpnProfileValidator.kt` | Validates `.ovpn` (`client`, `remote `, `<ca>`), `.conf` (`[Interface]`, `PrivateKey`, `[Peer]`, `PublicKey`, `Endpoint`), stub `.zip`. **Missing security sanitization** (`script-security`, `up`, `down`, `plugin`). | **Partial (Security Gap)** |
| `NetworkChangeDetector.kt` | Registers `ConnectivityManager.NetworkCallback`, logs Wi-Fi/Cellular changes, and line 32 stops at comment: `// A real implementation would trigger SwiftVpnService.ACTION_CONNECT here.` | **Disconnected** |
| `BatteryOptimizer.kt` | Reads battery % & charging state to pick `NORMAL`/`POWER_SAVE`/`AGGRESSIVE_POWER_SAVE` check intervals (`1s`/`5s`/`15s`). `checkBatteryState` is **never scheduled or polled**. | **Disconnected** |
| `SmartAutoSwitchManager.kt` | `shouldSwitch(healthStats)` checks `status == "Critical" \|\| packetLoss > 5.0f \|\| ping > 300`. Never executes or triggers any server switch. | **Disconnected** |
| `SmartAlertManager.kt` | Collects `healthStats` & `connectionState`, posts local notifications for `"Critical"` health or Kill Switch alert (fed mocked stats). | **Disconnected (Mock Inputs)** |
| `VpnAdvancedEngines.kt` (`AiVpnAssistant` & `DnsManager`) | Rule-based `analyzeFailure` / `recommendOptimization`, and `DnsManager` (`auto`, `Cloudflare 1.1.1.1`, `Google 8.8.8.8`, `Quad9 9.9.9.9`). Neither `SwiftVpnService` nor `VpnSettingsScreen` uses `DnsManager` or live failure diagnosis. | **Disconnected** |
| `VpnDownloadManager.kt` | Downloads `.ovpn` file with progress flow via `HttpURLConnection`. | **Working Utility** |
| `VpnDiagnosticsManager.kt` | Writes `diagnostics_<ts>.txt` to `filesDir/vpn_diagnostics`. | **Unwired in UI** |
| `VpnBackupManager.kt` | Writes JSON-like backup (`autoConnect`, `killSwitch`, `favorites`, `recents`); `restoreBackup` is a stub (`return true`). | **Partial / Stub** |
| `VpnAccountManager.kt` | In-memory guest/local/Swift account switcher; no auth persistence. | **Stub** |
| `VpnStoreManager.kt` | Static list of 5 `StoreItem`s (`swift_vpn`, `partner_proton`, `partner_windscribe`, `enterprise_corp`, `imported_custom`). | **Static Mock** |

#### E. Service Layer (`service/SwiftVpnService.kt`)
- Runs Android `VpnService` foreground lifecycle with Disconnect & Refresh notification actions, **but operates as a simulated loopback**:
  - `Builder().addAddress("10.0.0.2", 24)` explicitly leaves out routing (`// No default route to avoid blocking network in dummy mode`).
  - Does **not** call `addDnsServer(...)` (`DnsManager.selectedDns` ignored).
  - Does **not** look up `serverId` / `openVpnConfigBase64` from `VpnServerManager` (only prints `"Connected to $serverId"` in notification).
  - Does **not** run OpenVPN native protocol, socket `protect()`, or real packet forwarding.
  - Simulates `pingSim = 45`, `VpnHealthStats(status = "Excellent", ping = 45, packetLoss = 0f, stability = 1.0f)`, and `VpnSecurityStatus(..., overallScore = 100)`.
  - Lines 193-195 contain an unimplemented comment: `// Attempt to switch servers gracefully...`.

#### F. Presentation & Compose UI (`presentation/VpnViewModel.kt`, `presentation/ui/*`)
1. **`VpnViewModel.kt`:**
   - Combines domain flows into `VpnUiState`; refreshes servers on `init`.
   - *Bugs:* `selectedCountry` & `selectedProtocol` fields (`VpnViewModel.kt:56-57`) are **never wired** into filtering; `downloadProviderConfig` calls `profileValidator.validateProfile(file)` but **never calls `providerManager.addProfile(...)`**; `uiState` settings/favorites/recents are never persisted.
2. **`VpnEngineScreen.kt` (896 lines):**
   - **Critical CTA Button Bug (`VpnEngineScreen.kt:367-375`):** Renders `"CONNECT"` **only** when `DISCONNECTED || FAILED`. When in `IDLE`, `READY`, or `PERMISSION`, it renders red `"DISCONNECT"`!
   - **Fake Exit IP (`VpnEngineScreen.kt:347`):** Displays `"185.12.${(10..250).random()}.${(10..250).random()}"` on recomposition; Copy IP (`line 349`) is `/* Copy */`.
   - **Permanent Demo Banner (`VpnEngineScreen.kt:155-179`):** Hardcodes `"Demonstration Mode: Operates as a local-loopback tunnel only..."`.
   - **Direct Container Access (`VpnEngineScreen.kt:108`):** Calls `VpnEngineDependencyContainer.serverManager.getBestServerRecommendation()` directly instead of via `VpnViewModel`.
   - **Ignored Filtered List (`VpnEngineScreen.kt:201`):** Passes `uiState.servers` instead of `uiState.filteredServers` to `ServerSelectorScreen`.
   - **Fake/Hardcoded Telemetry:**
     - Network card (`line 401`) hardcodes `"Wi-Fi (${uiState.healthStats.status})"` even on cellular.
     - Server Health card (`line 504`) displays `"Load: ${selectedServer?.load ?: 0}%"` (confusing VPN Gate `NumVpnSessions` count with percentage).
     - `LiveTrafficGraph` (`line 542`: `// Fake Real-time Graph Visualizer`) draws synthetic sine/cosine waves.
     - `StatsTab` (`lines 615-660`) hardcodes `"United States"`, `"WireGuard"`, and a static `"Module Health Status"` list.
   - **Incomplete `ProfilesTab` (`lines 704-799`):** Restore button (`line 725`) is `/* Future: File Picker for Restore */`; saved profiles only have a Delete icon and **no Connect button**.
   - **Anti-pattern:** Wraps Compose `onClick` lambdas in `android.os.Handler(android.os.Looper.getMainLooper()).post { ... }`.
3. **`ServerSelectorScreen.kt` (162 lines):**
   - Filters `All`, `Favorites`, `Fastest` (`it.ping > 0`), `Best Quality` (`qualityScore`), and text search.
   - Parameter `onBack` (`line 29`) is unused.
   - Missing protocol filters (`TCP 443` / `UDP`), pre-flight probe verification badges, country grouping, and dead/blacklisted indicators.
4. **`VpnSettingsScreen.kt` (220 lines):**
   - Accepts `onGenerateDiagnostics: () -> Unit` (`line 24`) **but never renders a Diagnostics button**.
   - Exposes toggles (`autoConnect`, `connectOnWifi`, `killSwitch`, `splitTunneling`, `alwaysOn`, `autoRefreshInterval`, `refreshOnAppOpen`, `refreshOnVpnScreenOpen`, `refreshOnWifiOnly`, `backgroundRefresh`), yet **none are persisted** and refresh toggles are not enforced by `WorkManager`/lifecycle observers.
   - Missing Settings UI for already-existing `DnsManager` (`Auto / Cloudflare / Google / Quad9`), `VpnConnectionMode` presets, Browser-Only Split Tunneling mode, Prefer TCP 443, and WebRTC leak protection.

---

## Part 2: Product Vision, Goals & Scope (Dynamic VPN Gate)

### 2.1 Why Dynamic VPN Gate Fits Swift Browser
University of Tsukuba's **VPN Gate Academic Experiment** provides free, volunteer-hosted OpenVPN relay servers worldwide via a public feed (`vpngate.net/api/iphone/`), requiring zero API keys or subscription billing. However, volunteer nodes go offline unpredictably, get throttled on mobile networks, and sometimes push unsafe/stale configs. Integrating VPN Gate dynamically turns Swift Browser's existing `:vpn-engine` skeleton into a true **Built-in Privacy VPN** that differentiates Swift Browser from Chrome/stock WebView browsers—without charging users or breaking other apps on their phone.

### 2.2 Goals
- **G1 — Zero-Mock Production Engine:** Replace dummy `10.0.0.2` loopback, mock adapters, fake IPs, and hardcoded stats with a live OpenVPN tunnel + real byte/RTT telemetry.
- **G2 — Instant Perceived Speed (`< 150ms` UI load, `<= 8s` Connect):** Serve cached & persisted server inventory via Room while pre-probing top candidates asynchronously in the background.
- **G3 — Dynamic Dead-Node Elimination:** Ensure users rarely hit timeouts caused by dead volunteer servers via 3-tier verification, `SmartScore` ranking, 3-candidate fallback queue, and exponential failure blacklisting.
- **G4 — Swift Browser Differentiation:** Provide **Browser-Only Split Tunneling** (`addAllowedApplication`) and **WebRTC Leak Protection** (`:browser-engine`), plus DNS leak blocking via `DnsManager`.
- **G5 — Google Play Policy Compliance:** Explicit user consent explaining volunteer academic relay privacy before `VpnService.prepare()`, plus Android 14+ foreground service compliance.

### 2.3 Non-Goals (Out of Scope for This Release)
- Paid subscription billing or `Login Swift Account (Cloud)` backend (`VpnAccountManager` stays local/hidden until cloud auth exists).
- Sourcing WireGuard endpoints from VPN Gate (VPN Gate public feed provides OpenVPN `.ovpn` configs only; `WireGuardAdapter` applies strictly to user-imported `.conf` profiles).
- Full system-wide ad/malware filtering beyond DNS selection & WebRTC/browser privacy.

---

## Part 3: Dynamic VPN Gate Functional Requirements

Every requirement below explicitly maps onto `:vpn-engine`'s existing classes so zero duplicate architecture is created.

### FR-1: DI Cleanup, Gradle Dependencies & Manifest Compliance
- **Files:** `VpnEngineDependencyContainer.kt`, `VpnEngineActivity.kt`, `build.gradle.kts`, `AndroidManifest.xml`, `consumer-rules.pro`.
- Move `object VpnEngineDependencyContainer` out of `VpnEngineActivity.kt` into `VpnEngineDependencyContainer.kt` (eliminating the empty placeholder file). Expose `AppDatabase` (Room), `VpnPreferencesStore` (DataStore), `VpnGateRepository`, `VpnGateProber`, and `OpenVpnEngine` through this container.
- Add dependencies to `vpn-engine/build.gradle.kts`:
  - `com.squareup.okhttp3:okhttp` (TLS mirror fetching & live HTTP `204` verification through tunnel)
  - `androidx.room:room-runtime`, `androidx.room:room-ktx` + KSP compiler (server cache + health/blacklist history + session stats)
  - `androidx.datastore:datastore-preferences` (persist `VpnSettings`, `selectedDns`, `VpnConnectionMode`, favorites/recents)
  - `androidx.work:work-runtime-ktx` (`autoRefreshInterval` & `backgroundRefresh` sync constraints)
  - OpenVPN execution library (`de.blinkt.openvpn` / `ics-openvpn` AAR or native `openvpn` core JNI wrapper)
  - `junit`, `kotlinx-coroutines-test`, `mockk` for unit testing.
- Update `vpn-engine/src/main/AndroidManifest.xml` for Android 14+ (`API 34+`): add `android:foregroundServiceType="specialUse"` on `SwiftVpnService` with `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="User-initiated encrypted VPN tunnel for Swift Browser"/>`.
- Update `VpnEngineActivity.kt`: replace `startService` with `ContextCompat.startForegroundService`, track `pendingServerId` explicitly across `vpnPermissionLauncher`, and display the Play Store disclosure dialog before triggering `VpnService.prepare()`.

### FR-2: Resilient Multi-Source Sync & Offline Room Cache
- **Files:** `VpnGateProvider.kt`, `VpnServerManager.kt`, new `VpnGateCacheDao` (Room).
- **4-Stage Fetch Waterfall:**
  1. **Memory Flow (`_servers`):** Immediate display if refreshed within 5 minutes.
  2. **Room Persistent Cache:** Load cached servers within `< 150ms` on cold start (`refreshServers()` no longer has `delay(800)`!). Mark entries stale if older than `6` hours while fetching fresh data in background.
  3. **Primary Official Feeds:** Try `https://www.vpngate.net/api/iphone/` first; fallback to `http://www.vpngate.net/api/iphone/` if TLS/ISP-blocked.
  4. **Mirror / Edge Proxy Fallback:** If primary endpoints fail or rate-limit, fetch from configurable secondary mirrors (e.g., Cloudflare Worker mirror / GitHub Actions snapshot JSON-or-CSV mirror hosted for Swift Browser) with exponential retry (`1s -> 2s -> 4s`) and HTTP `ETag`/`If-Modified-Since` bandwidth saving.
- Enforce `VpnSettings`: check active transport via `NetworkChangeDetector` when `refreshOnWifiOnly = true`, schedule periodic refresh via `WorkManager` only when `autoRefreshInterval > 0` (`NetworkType.UNMETERED` if `refreshOnWifiOnly`), and honor `refreshOnAppOpen` / `refreshOnVpnScreenOpen`.

### FR-3: RFC-4180 CSV Parser, Deterministic IDs & `.ovpn` Security Sanitizer
- **Files:** `VpnGateProvider.kt`, `VpnServer.kt`, `VpnProfileValidator.kt`.
- **RFC-4180 CSV State Machine Parser:** Parse quoted fields properly so `"Korea, Republic of"` stays in `CountryLong` and `parts[14]` (`OpenVPN_ConfigData_Base64`) is always aligned. Validate column count (`>= 15`).
- **Eager Light Config Extraction:** Decode `OpenVPN_ConfigData_Base64` (`Base64.DEFAULT`), extract:
  - `remoteIp` (replacing misuse of `city = ip`!)
  - `remotePort` (e.g., `443`, `1194`, `1195`, `995`)
  - `transportProto` (`TCP` / `UDP`)
  - Preserve `<ca>`, `<cert>`, `<key>`, `<tls-auth>` / `<tls-crypt>`, `cipher`, `auth`.
- **Deterministic ID Generation:** Replace `UUID.randomUUID().toString()` with:
  ```kotlin
  val stableId = "${remoteIp}_${remotePort}_${transportProto.lowercase()}"
  ```
  Guarantees Favorites, Recents, Active Selection, Blacklist Cooldowns, and Local Success Rates persist cleanly across refreshes.
- **Strict `.ovpn` Allowlist Sanitizer (`VpnProfileValidator.kt`):**
  - Applied to **both** VPN Gate configs and user-imported `.ovpn` files (`OpenVpnAdapter` / `ProfilesTab`).
  - **Reject / Strip Dangerous Directives:** `script-security`, `up`, `down`, `route-up`, `ipchange`, `client-connect`, `client-disconnect`, `learn-address`, `auth-user-pass-verify`, `plugin`, `management` (external), `setenv`.
  - Log stripped directives cleanly in `VpnStateManager` (`WARN`) and abort import if required directives (`client`, `remote`, `<ca>`) are missing.

### FR-4: Asynchronous Pre-Flight Prober, SmartScore & Exponential Blacklist
- **Files:** `VpnServerManager.kt`, new `VpnGateProber.kt`, new `ServerHealthEntity` / `ServerHealthDao` (Room).
- **Fix Invalid Ping Bug:** Exclude `ping <= 0` from fastest-server selection; fallback cleanly if all nodes report missing ping.
- **Composite `SmartScore` (0..100+ normalized, mode-aware via `VpnConnectionMode`):**
  - Speed throughput (log-scaled Mbps from VPN Gate `Speed` column)
  - Latency / RTT (`livePingMs` if pre-probed, else CSV `Ping`)
  - Low congestion (`NumVpnSessions` relative to capacity)
  - Stability (`Uptime` + `VpnGate Score`)
  - Local Historical Success Rate (`successCount / (successCount + failCount)` from Room)
  - Transport bonus (boost `TCP 443` when `preferTcp443` enabled or on cellular/restrictive networks; boost `UDP` in `GAMING`/`STREAMING` mode)
  - Minus recent failure penalty.
- **Parallel Asynchronous Pre-Flight Prober (`VpnGateProber`):**
  - Before Quick Connect or top-list rendering, take top `N = 20` candidates (never full 500+ list!) with concurrency capped at `8` (`Semaphore(8)`) on `Dispatchers.IO`:
    - Open raw non-blocking TCP socket to `(remoteIp, remotePort)` with `1500ms` connect timeout; record real measured `livePingMs`.
    - For UDP nodes where TCP socket isn't applicable, transmit a single `P_CONTROL_HARD_RESET_CLIENT_V2` packet (`9..14` bytes) with `1500ms` UDP recv timeout; verify server `P_CONTROL_HARD_RESET_SERVER_V2` response before marking `"Verified Ready"`.
- **Exponential Backoff Blacklist (Room DAO):**
  - Track consecutive connection/stall failures per `stableId`:
    - `1` failure -> cooldown **`5 minutes`**
    - `2` failures -> cooldown **`20 minutes`**
    - `>= 3` failures -> cooldown **`2 hours`**
  - Blacklisted nodes are skipped automatically by `Quick Connect`, `Auto Failover`, and filtered out or badged `"Temporarily Unreachable"` in `ServerSelectorScreen`.

### FR-5: Production OpenVPN Tunnel Runtime (`SwiftVpnService.kt`)
- **Files:** `SwiftVpnService.kt`, `OpenVpnAdapter.kt`, `VpnAdvancedEngines.kt` (`DnsManager`).
- Replace simulated loopback (`10.0.0.2`, `delay(...)`) with actual OpenVPN execution:
  - Receive `EXTRA_SERVER_ID` (or `EXTRA_PROFILE_ID`) via Intent -> resolve sanitized `.ovpn` config from `VpnServerManager` / `ProviderManager`.
  - Configure `VpnService.Builder`:
    - Set MTU (`1500` / tuned per `.ovpn` `tun-mtu`).
    - Apply DNS servers from `DnsManager.selectedDns` (`Cloudflare 1.1.1.1 / 1.0.0.1`, `Google 8.8.8.8 / 8.8.4.4`, `Quad9 9.9.9.9`, or server-pushed DNS when `auto`) — preventing ISP DNS leaks!
    - Disable/sinkhole IPv6 if remote VPN Gate server only assigns IPv4 (`no ipv6` / block unrouted family) so IPv6 leaks never bypass tunnel!
    - Protect transport socket (`VpnService.protect(socketFd)`) to prevent routing loops.
    - Honor `settings.killSwitch`: configure `Builder.setMetered(false)` and `allowBypass = false` (plus OS Always-On + Lock-Down guidance/blocking behavior when tunnel drops before intentional disconnect).
- **Post-Tunnel Live Health Check (`204` Probe):**
  - After OpenVPN reports TUN UP, perform an HTTP GET to a lightweight `generate_204` endpoint **through the VPN socket**, plus real exit-IP check (over HTTPS) — ONLY THEN transition `TUNNEL_READY -> CONNECTED` and publish real exit IP & verified country to `VpnStateManager`.
- **Real Telemetry Replacing Mocks:**
  - Feed `VpnTrafficStats` from actual OpenVPN byte counters / `TrafficStats` delta per interval (`BatteryOptimizer` interval: `1s` normal, `5s` power save, `15s` aggressive power save).
  - Feed `VpnSecurityStatus` strictly from verified runtime flags (real OpenVPN cipher active, custom DNS enforced, WebRTC leak policy active in `:browser-engine`).

### FR-6: 3-Candidate Auto-Fallback, Silent Failover & Network-Switch Recovery
- **Files:** `SwiftVpnService.kt`, `SmartAutoSwitchManager.kt`, `NetworkChangeDetector.kt`, `BatteryOptimizer.kt`, `VpnAdvancedEngines.kt` (`AiVpnAssistant`).
- **3-Candidate Connect Queue:** Pressing Connect builds a 3-node ranked queue `[Primary, Backup_1, Backup_2]` preferring diversity across subnets and `TCP 443` fallback if `UDP` stalls.
  - Handshake timeout per candidate: **`12 seconds`**.
  - On failure/timeout -> record failure in Room Blacklist -> transition silently (`CONNECTING -> RECOVERING`) to Backup_1 without bouncing user back to disconnected UI unless all 3 fail (then `FAILED` + `AiVpnAssistant.analyzeFailure(...)` actionable suggestion + `SmartAlertManager` notification).
- **Mid-Session Stall & Health Auto-Switch:**
  - `SwiftVpnService` monitors live stats on `BatteryOptimizer` cadence:
    - If `SmartAutoSwitchManager.shouldSwitch(healthStats)` stays critical across 2 consecutive checks OR zero RX bytes occur for **`10 seconds`** while `ConnectivityManager` shows internet available -> trigger seamless switch (`VpnStateManager.incrementReconnect()`), penalize old node, and promote standby verified node.
- **Live `NetworkChangeDetector` Binding:**
  - Replace dead comment (`line 32`) with real listener dispatch:
    - On network handoff (`Wi-Fi <-> Cellular`) while `CONNECTED`: probe active OpenVPN socket (5s timeout); if dead -> trigger seamless reconnect/MOBIKE-style fast re-dial.
    - On joining untrusted/unencrypted Wi-Fi when `settings.connectOnWifi = true`: auto-start `SwiftVpnService` connect flow using top `SmartScore` verified server.

### FR-7: Swift Browser Exclusive Features (`Browser-Only Split Tunneling` & `WebRTC Leak Lock`)
- **Browser-Only Split Tunneling (`SwiftVpnService.kt`):**
  - When `settings.splitTunneling` / Browser-Only VPN mode is active: call `builder.addAllowedApplication(context.packageName)` so **only Swift Browser** routes through VPN Gate! Other apps (banking/UPI, background downloads, streaming apps) bypass the slower public relay automatically. Keep option for Full-Device VPN mode as well.
- **WebRTC IP-Leak Guard (`:vpn-engine` <-> `:browser-engine`):**
  - While `VpnEngineProvider.api.isConnected()` is true, `:browser-engine` sets WebView / browser WebRTC policy to prevent STUN/TURN UDP local/public IP discovery outside the VPN tunnel, updating `VpnSecurityStatus.webrtcLeakProtected` truthfully.

### FR-8: ViewModel & Compose UI Fixes & Completion
- **Files:** `VpnViewModel.kt`, `VpnEngineScreen.kt`, `ServerSelectorScreen.kt`, `VpnSettingsScreen.kt`.
- **Mandatory Bug Fixes:**
  1. Fix primary button in `VpnEngineScreen.kt:367-375`: show `"CONNECT"` for `IDLE, READY, DISCONNECTED, FAILED`; show `"DISCONNECT"` / `"CANCEL"` during `PERMISSION, IMPORTING, PARSING, CONNECTING, AUTHENTICATING, TUNNEL_READY, CONNECTED, DISCONNECTING, RECOVERING`.
  2. Remove `"Demonstration Mode"` error banner (`VpnEngineScreen.kt:155-179`); replace with concise compact pill: `"Active: OpenVPN • Browser-Only"` / `"Full Device"` + verified Exit IP (`copy` wired to `LocalClipboardManager`).
  3. Delete fake `"185.12.${random}.${random}"` exit IP (`line 347`), fake sine-wave graph disclaimer (`line 542`), hardcoded `"Wi-Fi"` string (`line 401`), `"Load: X%"` wording (`line 504` -> `"${load} sessions"`), and static `"United States"`/`"WireGuard"`/`Module Health` mocks in `StatsTab`.
  4. Replace `VpnEngineDependencyContainer.serverManager` direct access in `VpnEngineScreen.kt:108` with `uiState.recommendedServer` from `VpnViewModel`.
  5. Pass `uiState.filteredServers` (not `uiState.servers`) to `ServerSelectorScreen` (`VpnEngineScreen.kt:201`) and wire `selectedCountry` / `selectedProtocol` (`VpnViewModel.kt:56-57`) + Protocol chips (`All`, `Fastest Verified`, `Favorites`, `TCP 443`, `UDP`). Wire unused `ServerSelectorScreen.onBack`.
  6. Fix `VpnViewModel.downloadProviderConfig` to validate, sanitize, and call `providerManager.addProfile(...)`; add a `"Connect"` button to each `VpnProfile` card in `ProfilesTab`.
  7. Remove unnecessary `Handler(Looper.getMainLooper()).post` wrappers inside Compose `onClick` lambdas.
  8. Complete `VpnSettingsScreen`:
     - Add **"DNS Provider"** selector (`DnsManager`: Auto / Cloudflare `1.1.1.1` / Google `8.8.8.8` / Quad9 `9.9.9.9`)
     - Add **"VPN Mode"** selector (`VpnConnectionMode`: `NORMAL, GAMING, STREAMING, PRIVACY, BATTERY_SAVER, MAXIMUM_SPEED`)
     - Add **"VPN Scope"** selector (`Browser-Only` vs `Full Device`) & **"Prefer TCP 443 (Anti-Block)"** toggle
     - Render **"Export Diagnostics"** button wired to existing `onGenerateDiagnostics` (`line 24`)
     - Wire **`Restore`** in `ProfilesTab` (`line 725`) to `ActivityResultContracts.GetContent()` + real JSON restoration in `VpnBackupManager.restoreBackup`.
     - Hide or disable mock `"Login Swift Account (Cloud)"` dropdown item (`VpnEngineScreen.kt:131`).

### FR-9: Google Play Policy & Transparency Disclosure
- Before launching `VpnService.prepare()`, display an explicit, dismissible **VPN Privacy & Volunteer Relay Consent** sheet stating:
  - *"Swift Browser Free VPN routes encrypted tunnel traffic via volunteer relay servers participating in the University of Tsukuba VPN Gate Academic Experiment. Volunteer hosts may record connection timestamps/IP metadata per VPN Gate policy. Please avoid logging into ultra-sensitive financial accounts over unknown public volunteer nodes."*
- Provide a 1-tap toggle to switch back to `"Browser-Only Mode"` or custom `.ovpn`/`.conf` private profiles anytime.

---

## Part 4: Non-Functional Requirements & Acceptance Criteria

### 4.1 Performance & Reliability Targets
| Metric | Target SLA | Verification Source |
|---|---|---|
| Cached server list load (cold start) | `<= 150 ms` | Room `VpnGateCacheDao` -> `VpnViewModel` (no `delay(800)`) |
| Pre-flight probe (top 20 candidates, 8 concurrent) | `<= 2.5 s` | `VpnGateProber` unit/instrumentation benchmark |
| 1-Tap Connect (to first verified node / 3-queue) | `<= 8 s` (p75) | `SwiftVpnService` `CONNECTING -> CONNECTED` timestamp delta |
| Silent Failover (stall/drop recovery) | `<= 5 s` (after 10s stall trigger) | Simulated TUN stall test -> next candidate `TUNNEL_READY` |
| DNS / IPv6 Leak Rate | `0` un-tunneled queries while connected | `DnsManager` + IPv6 block verification + exit-IP check |
| Battery impact while connected | Polling scales `1s / 5s / 15s` dynamically | `BatteryOptimizer` active interval logs |

### 4.2 Verifiable Acceptance Criteria
1. **AC-1 (No CSV Corruption):** Parsing a CSV line containing `"Korea, Republic of"` preserves `country = "Korea, Republic of"` and extracts valid decodable Base64 `.ovpn` config + `remoteIp`, `remotePort`, `transportProto`.
2. **AC-2 (Stable Identity):** Refreshing `VpnGateProvider` twice for identical `(ip, port, proto)` yields identical `server.id`; favorited/recent items remain matched.
3. **AC-3 (Fastest Selection Accuracy):** Given servers with `ping = -1`, `ping = 210`, and `ping = 45`, `getFastestServer()` and `SmartScore` never pick `ping = -1`.
4. **AC-4 (Config Sanitization):** Any `.ovpn` containing `script-security 2`, `up /tmp/x.sh`, or `down ...` has those directives stripped and logged before execution.
5. **AC-5 (Connect Button State):** On fresh launch (`VpnConnectionState.IDLE` or `READY`), `VpnEngineScreen` primary button clearly displays `"CONNECT"`, not `"DISCONNECT"`.
6. **AC-6 (End-to-End Real Tunnel & Fallback):** Connecting to a deliberately dead/blackholed primary IP automatically records failure in Room, switches to Candidate #2 within 12s, verifies HTTP `204` over TUN, displays real VPN exit IP (never `185.12.x.y`), and loads web pages inside `:browser-engine`.
7. **AC-7 (Browser-Only Split Tunneling):** When Browser-Only mode is enabled, only `context.packageName` routes via VPN TUN (`addAllowedApplication`); external apps retain direct ISP routing.

---

## Part 5: Phased Implementation Roadmap

1. **Phase 1 — Foundation Cleanup, Persistence & UI Correctness (No Native Risk):**
   - Consolidate `VpnEngineDependencyContainer.kt`, add Room/DataStore/OkHttp/WorkManager to `build.gradle.kts`, update `consumer-rules.pro` & Android 14 `AndroidManifest.xml`.
   - Fix `VpnGateProvider` (RFC-4180 CSV parser, deterministic `stableId`, `remoteIp`/`remotePort`/`transportProto`, multi-mirror fetch), `VpnProfileValidator` sanitizer, `VpnServerManager` (`ping > 0`, remove `delay(800)`), and `VpnViewModel` (`downloadProviderConfig`, filters, state persistence).
   - Fix all Compose UI bugs (`VpnEngineScreen` CONNECT CTA, remove fake random IP/sine wave disclaimer/static StatsTab, wire `ServerSelectorScreen` & `VpnSettingsScreen` diagnostics/DNS/mode toggles, complete `VpnBackupManager` restore).
2. **Phase 2 — Pre-Flight Probing, SmartScore & Cooldown Engine:**
   - Implement `VpnGateProber` (Semaphore-bounded TCP/UDP handshake probes) + `ServerHealthDao` exponential backoff blacklist (`5m -> 20m -> 2h`) + mode-aware `SmartScore`.
3. **Phase 3 — Native OpenVPN Core in `SwiftVpnService`:**
   - Integrate OpenVPN engine (`ics-openvpn` / native core), TUN routing, `DnsManager` injection, IPv6 leak blocking, socket `protect()`, HTTP `204` live check, Browser-Only Split Tunneling (`addAllowedApplication`), and real traffic byte counters.
4. **Phase 4 — Autonomous Failover, Network Recovery & Browser Integration:**
   - Connect `SmartAutoSwitchManager`, `BatteryOptimizer`, `NetworkChangeDetector`, `AiVpnAssistant`, and `SmartAlertManager` into `SwiftVpnService`'s 3-candidate connect & `10s` stall failover loop; wire WebRTC leak lock in `:browser-engine` + Play Store consent modal + `:app` quick-status pill.
5. **Phase 5 — Verification Plan (Run Once Authorized):**
   - JVM unit tests (`VpnGateCsvParserTest`, `VpnConfigSanitizerTest`, `VpnServerRankingTest`, `BlacklistBackoffTest`), `:vpn-engine` Gradle compile/lint check, and real-device VPN Gate connection, failover, Wi-Fi->4G switch, Browser-Only split-tunnel, and DNS/WebRTC leak tests.
