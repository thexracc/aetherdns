# AetherDNS — Android Integration & VpnService Architecture (Personal-Use Revision)

**Status:** APPROVED baseline v2.2 — owner sign-off recorded 2026-12-31; M0 in progress · **Version:** 2.2 · **Date:** 2026-12-31
**Depends on:** `ARCHITECTURE.md` §3/§6/§7/§9, `NETWORKING.md` §1/§9, `SECURITY.md` §4/§7, `OWNER_DECISIONS.md`, `DECISIONS.md` (ADR-002/003/004/007/012/014/018)
**Grounding:** Phase 0 audit §§1–3; verified reference source (`DnsVpnService.kt`, `DnsVpnPlugin.kt`, `BootReceiver.kt`, manifest/build files); Android `VpnService`/AOSP behavior and routing corrections per `NETWORK_ROUTING_REVIEW.md` (historical review record). Every reference defect called out below was re-read from source on 2026-12-31.
**v2.2 sign-off:** Owner approved O-1/O-2/O-6/O-13 and confirmed O-3/O-4/O-5/O-7/O-8 on 2026-12-31 (see `OWNER_DECISIONS.md` §3); `compileSdk`/`targetSdk 36` fixed with no 35 fallback; canonical MIT copyright line `Copyright (c) 2026 AetherDNS contributors`; ADR-008 signing procedure clarified. Technical baseline unchanged.
**v2.1 revision:** Virtual-DNS-only routes and distinct local/virtual addresses; remove resolver/fallback/curated routes and `curated-routes.json`; explicit `ipv6=false` `allowFamily(AF_INET6)` behavior; TUN fd non-blocking + poll/eventfd; MTU-derived EDNS caps; Private DNS guidance. Device-specific outcomes remain `[UNVERIFIED]` until Galaxy A22 testing.

Labels: `[VERIFIED]` `[DECISION]` `[RECOMMENDATION]` `[ASSUMPTION]` `[OPEN]`.

---

## 1. Android application layer

### 1.1 Process and composition root

```
AetherApp : Application
 └─ AppContainer (manual DI, created once per process)
     ├─ Dispatchers (Default, IO, Main)
     ├─ SettingsRepository (DataStore)
     ├─ ResolverRepository (bundled presets asset + custom resolvers JSON)
     ├─ SecretStore (Keystore AES-GCM)
     ├─ DiagnosticsRepository (ring buffer, stats)
     ├─ VpnController (process-wide state + intents to service)
     └─ EngineFactory (creates NativeEngine)
```

- Everything is constructed in `AppContainer`; ViewModels receive dependencies through an explicit factory. No service locator, no Hilt/Dagger/KSP/Koin. `[DECISION]` ADR-012.
- `AetherApp` initializes the native library once (`System.loadLibrary("aetherdns_core")`) and installs an uncaught-exception hook that writes a redacted record to the local ring (no upload; O-9).
- The VPN service runs in the **same process** as the UI (no `android:process`), so state is shared through `VpnController` without Binder/broadcast complexity. Process death is handled by persistence (§2.8).
- There is no `CatalogRepository`, no profiles repository, no remote fetch code, no WebView/Capacitor.

### 1.2 MainActivity and Compose navigation

- `MainActivity : ComponentActivity`, `enableEdgeToEdge()`, `setContent { AetherTheme { AetherNavHost() } }`.
- Navigation Compose with type-safe routes (kotlinx.serialization):

```
OnboardingGraph (first run only):
  Welcome → HowItWorks (honest limitations) → VpnConsent → NotificationPermission → AlwaysOnGuidance
MainGraph:
  Dashboard
  Resolvers (tabs: All / Custom)
  ResolverDetail(resolverId)
  ResolverEditor(resolverId? = null)        // create/edit custom; presets view-only + duplicate-to-custom
  Settings
  Diagnostics
  Logs
  About
```

- **Three** bottom-navigation destinations: **Dashboard, Resolvers, Settings**. Diagnostics/Logs/About are pushed from Settings/Dashboard.
- Onboarding is skipped after successful completion; VPN consent is re-requested only if `VpnService.prepare` returns non-null.
- Predictive back is supported; the dashboard intercepts back only while a connect/disconnect transition is running (with confirmation if needed).
- Adaptive layout is optional; phone portrait on the Galaxy A22 is the primary target. No two-pane requirement.

### 1.3 ViewModel and state architecture

One ViewModel per screen, UDF:

```kotlin
class DashboardViewModel(
  private val vpn: VpnController,
  private val resolvers: ResolverRepository,
  private val diagnostics: DiagnosticsRepository,
) : ViewModel() {
  val state: StateFlow<DashboardUiState> = combine(
    vpn.state, resolvers.activeResolver, diagnostics.summary
  ) { v, r, s -> DashboardUiState.from(v, r, s) }
    .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DashboardUiState.Loading)

  private val _effects = Channel<DashboardEffect>(Channel.BUFFERED)
  val effects = _effects.receiveAsFlow()

  fun onConnectClick() { /* validate, vpn.connect(activeResolver) or emit PermissionRequired */ }
  fun onDisconnectClick() { vpn.disconnect() }
  fun onResolverClick(id: String) { /* emit Navigate */ }
}
```

Rules:

- UI state is immutable data; `StateFlow` collected with `collectAsStateWithLifecycle`.
- One-shot navigation/snackbars use `Channel<Effect>`, never state flags.
- ViewModels never hold `Context`, `VpnService`, or `NativeEngine`; repositories/`VpnController` do.
- All suspend calls use injected dispatchers; no `GlobalScope`, no `runBlocking` in UI.
- Stats polling starts only while the Dashboard/Diagnostics is visible (`SharingStarted.WhileSubscribed`), so background UI does not wake the engine.
- Compose stability: domain models are `@Immutable` data classes; lists use stable keys; animations do not depend on live packet counters.

### 1.4 Persistence

| Store | Implementation | Schema | Migration |
|---|---|---|---|
| Settings | Preferences DataStore | typed keys + validation | versioned key migrations |
| Custom resolvers | JSON file `resolvers.json` | `schema_version: 1` | explicit migration functions; reject unknown future version |
| Bundled presets | Asset `presets.json` | `schema_version: 1` | immutable; bundled with app; validated by repo tests/CI |
| Curated routes | **Not present in v2.1** | — | Removed by `NETWORK_ROUTING_REVIEW.md`; no route-list asset |
| Desired VPN state | SharedPreferences (`service_state`) | primitive keys (`desired`, `activeResolverId`, `fallbackIds`, `configHash`, `updatedAt`) | validated on restore |
| Secrets | Keystore-encrypted `secrets.bin` | AES-256-GCM, AAD = schema+entry | key alias rotation; decrypt failure → re-entry |

- JSON writes are atomic: write temp in the same directory → `fsync` → `rename` → directory `fsync` (best-effort on Android). A crash never leaves a half-written config.
- Reads validate the whole document before applying; on failure the previous file is preserved and the UI shows an error (no partial application).
- Import/export uses SAF (`ActivityResultContracts.OpenDocument` / `CreateDocument`) with `application/json`; export redacts secrets unless explicitly included. Own-format only; no legacy adapter from the reference app (owner re-enters a few resolvers manually).
- No Room/SQLite, no profiles file, no remote catalog file. Data is small (≤ 64 custom resolvers, no history). `[DECISION]` ADR-013.
- `allowBackup=false` and data-extraction rules exclude all app data (`SECURITY.md` §5).
- DoH path/query tokens are stored encrypted, decrypted only at service start, injected into the in-memory config `dohPath`, never persisted/logged/exported by Rust or Kotlin defaults.

### 1.5 Permission management

| Permission | Request mechanism | When | Denial behavior |
|---|---|---|---|
| VPN consent | `VpnService.prepare` → `StartActivityForResult` | Onboarding / first connect | Stay `PermissionRequired`; explain; allow retry |
| `POST_NOTIFICATIONS` (33+) | `RequestPermission` contract | Onboarding after VPN consent; also before first connect | VPN still works; notification may be hidden; show warning and link to settings |
| `RECEIVE_BOOT_COMPLETED` | Manifest (normal) | Install | Auto-start toggle disabled if unavailable |
| Network state | Manifest (normal) | Install | Required for network callbacks |

- No storage, location, contacts, accessibility, or package-visibility permissions.
- The consent launcher is owned by the Activity (`registerForActivityResult`), not by the service.
- If consent is revoked while connected, `onRevoke` handles teardown (§2.7). The UI never assumes consent persists.
- Notification denial does **not** block `startForeground` on API 33+; the FGS runs, but the drawer notification may be absent. The UI warns that background status is less visible; the system still shows the VPN indicator.

### 1.6 Error presentation

`AetherError` is a sealed type with stable code + user string resource + optional technical detail (redacted):

```kotlin
data class AetherError(
  val code: AetherErrorCode,
  @StringRes val userMessage: Int,
  val detail: String? = null, // shown only in Diagnostics; never in notifications
)
```

| Surface | Behavior |
|---|---|
| Dashboard | Inline `ErrorBanner` for connection/config errors with primary action (Retry / Open settings / Diagnostics) |
| Resolver editor | Field-level inline errors; save disabled until valid; optional "Test" only if implemented (not promised) |
| Snackbar | Transient save/import/export results, undo where applicable |
| Notification | Short, non-sensitive text ("DNS connection failed — tap to open"); no server secrets or qnames |
| Diagnostics | Technical code + timestamp + redacted detail; exportable |

No raw exception messages, stack traces, URLs with userinfo, or query names reach the UI by default. `ErrorMapper` is the single mapping point from native codes and I/O exceptions.

### 1.7 Responsiveness rules

- Native `create/start/stop/destroy` run on `Dispatchers.IO`, never on the main thread; `stop` may take up to the 2 s join timeout.
- Connect/disconnect buttons enter `Starting/Stopping` immediately and are disabled until the state settles or a timeout (10 s) surfaces an error.
- Compose never reads packet counters directly; stats are polled at 1 Hz only while visible and delivered as immutable snapshots.
- DataStore/JSON operations are `suspend` and off-main; import parsing is cancellable and length-capped.
- No `runBlocking` anywhere in the app module; lint rule/baseline enforces it.

---

## 2. VPN service layer

### 2.1 Manifest declaration

```xml
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />

<service
    android:name=".vpn.AetherVpnService"
    android:exported="false"
    android:permission="android.permission.BIND_VPN_SERVICE"
    android:foregroundServiceType="specialUse">
  <intent-filter>
    <action android:name="android.net.VpnService" />
  </intent-filter>
  <property
      android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
      android:value="vpn" />
</service>

<receiver
    android:name=".vpn.BootReceiver"
    android:exported="false"
    android:enabled="true">
  <intent-filter>
    <action android:name="android.intent.action.BOOT_COMPLETED" />
    <action android:name="android.intent.action.MY_PACKAGE_REPLACED" />
  </intent-filter>
</receiver>
```

- **Why `specialUse`, not `connectedDevice`:** `connectedDevice` describes external-device connections; `systemExempted` is signature/privileged and unavailable. `specialUse` + `vpn` subtype is the documented path for a VPN app and is forward-compatible with Android 14+. `[DECISION]` ADR-014. The reference's `connectedDevice` + unguarded `startForeground` (Phase 0 F-18) is explicitly not repeated.
- `BootReceiver` is **not exported**, uses no custom actions, and validates the persisted config before starting anything. The reference exported it and listened to a spoofable `QUICKBOOT_POWERON` action.
- No `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_STATE` permissions: AetherDNS does not toggle radios. The reference declared them unnecessarily.

### 2.2 Service commands and lifecycle

Intent actions (explicit, service-internal):

| Action | Payload | Semantics |
|---|---|---|
| `ACTION_START` | `config_hash` | Start/refresh; if already connected with same hash → no-op |
| `ACTION_STOP` | — | Owner-initiated stop; clear desired state |
| `ACTION_RESTART` | `config_hash` | Rebuild TUN/engine (active resolver/fallback/IPv6 change) |
| `ACTION_RESTORE` | — | Boot/sticky/always-on restore from persisted snapshot |

- `onStartCommand` returns `START_STICKY` for start/restore, `START_NOT_STICKY` for stop. A null intent is treated as `ACTION_RESTORE` (with strict validation). `[DECISION]` ADR-004/§2.8.
- All commands are serialized through a single `Mutex`/actor (`ServiceOrchestrator`) because `onStartCommand` can race with network callbacks and `onRevoke`.
- `onCreate` sets up notification channels, `VpnController` binding, and the network callback (registered when connected, unregistered on destroy).
- `onDestroy` is idempotent: stop engine, close PFD, unregister callbacks, clear `isRunning`, update `VpnController`.
- The service never starts a second engine or leaks a TUN; `ACTION_START` when running stops the old engine/TUN first (unlike the reference's `stopVpn()` + continue race).

### 2.3 Start sequence (detailed)

```
1. Validate config hash → load immutable ConfigSnapshot from ServiceStateStore/repository
2. state = Starting; startForeground(notification "Connecting…")   [guarded, try/catch]
3. Build VpnService.Builder:
     setSession("AetherDNS")
     setMtu(1500)
     addAddress("10.111.222.1", 32)                 // local TUN address (distinct from DNS)
     if (ipv6) addAddress("fd00::2", 128)
     addDnsServer("10.111.222.3")                   // synthetic virtual DNS only
     if (ipv6) addDnsServer("fd00::3")
     addRoute("10.111.222.3", 32)                   // ONLY virtual DNS routes
     if (ipv6) addRoute("fd00::3", 128)
     if (!ipv6) allowFamily(AF_INET6)               // keep IPv6 app traffic unblocked
     // NO resolver/fallback/curated routes, NO allowBypass(), NO default route
     // Constants are compile-time and shared with Rust; verified in contract tests
4. pfd = builder.establish(); if null → Error(TUN_ESTABLISH_FAILED)
5. engine = EngineFactory.create(configJson, callbacks); engine.start(pfd.fd)
6. await onEngineState(READY) with 5 s timeout
7. state = Connected; update notification
8. on any exception: engine.stop/destroy, close pfd, stopForeground, stopSelf, Error
```

- `startForeground` is called within the 5 s window and **inside try/catch**; a failure transitions to a visible `Error` and stops the service (no silent FGS death).
- The engine is created only after `establish()` so no thread runs without a valid fd.
- The UI never sees `Connected` before step 6 (`SI-12`).

### 2.4 TUN configuration

| Setting | Virtual-DNS-only split tunnel |
|---|---|
| Local TUN addresses | `10.111.222.1/32`; `fd00::2/128` when `ipv6=true` |
| Advertised DNS servers | synthetic virtual DNS only: `10.111.222.3`; `fd00::3` when `ipv6=true` |
| Routes | synthetic virtual DNS only: `10.111.222.3/32`; `fd00::3/128` when `ipv6=true` |
| Resolver/fallback/curated routes | **none** (removed in v2.1) |
| MTU | 1500 |
| Default route | never |
| allowBypass | never |
| `allowFamily(AF_INET6)` | called when `ipv6=false`; not needed when `ipv6=true` |
| TUN fd mode | non-blocking (default); Rust uses poll + eventfd, never a blocking read |
| Non-DNS traffic | outside VPN, except traffic deliberately addressed to the virtual DNS constant (dropped) |

- The **real resolver IPs are never added as DNS servers or routes**; they are used only by protected upstream sockets. Advertising real resolvers as DNS servers or routing them captures all protocols/ports to those IPs (blackholing HTTPS/QUIC/other non-DNS traffic). `[VERIFIED PLATFORM]` `VpnService.Builder.addRoute` filters by destination IP prefix only; longest prefix wins.
- Local TUN address and advertised virtual DNS address are distinct constants (`NETWORKING.md` §1.1); no `curated-routes.json` asset exists.
- IPv6: if `ipv6=false`, omit the v6 address/DNS/route and call `Builder.allowFamily(AF_INET6)` so ordinary IPv6 app traffic and IPv6 DNS to non-virtual servers are not blocked; IPv6 DNS is not intercepted in this mode. On v6-only/NAT64 networks keep IPv6 enabled; engine behavior there is `[UNVERIFIED]` until A22 testing. The engine still answers AAAA queries received over the IPv4 virtual DNS path.
- Non-UDP packets to the virtual DNS address (e.g. client TCP/53, TCP/853 Private DNS probes) are dropped by the TUN without RST/ICMP; clients time out (`NETWORKING.md` §13).
- TUN fd from `Builder.establish()` is non-blocking unless `setBlocking(true)` is called; AetherDNS does **not** call `setBlocking(true)`. Rust polls the fd plus an eventfd for wakeups and handles `EAGAIN` without busy-looping.
- There is no `STRICT` or other routing mode.

### 2.5 Foreground service and notification

- Channel `vpn_status`: `IMPORTANCE_LOW`, no sound, badge disabled; `vpn_errors`: `IMPORTANCE_DEFAULT` for one-shot failures (optional).
- Ongoing notification:
  - Title: "AetherDNS"
  - Text: "Connected · <resolver name>" / "Connecting…" / "Waiting for network…"
  - Small icon: monochrome vector (not a launcher mipmap; fixes the reference's cosmetic issue)
  - Actions: **Disconnect** (`ACTION_STOP`) and **Open app**; `PendingIntent` immutable, explicit component
  - `setOngoing(true)`, `setOnlyAlertOnce(true)`, `setShowWhen(false)`, `VISIBILITY_PRIVATE` (resolver name hidden on lock screen by default; setting can show it)
  - `setCategory(CATEGORY_SERVICE)`
- `startForeground` uses `ServiceCompat.startForeground(this, ID, notification, type)` where `type = FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34+, else `0`/2-arg. Wrapped in `try/catch (Throwable)`, mapping `SecurityException`/`MissingForegroundServiceTypeException`/`ForegroundServiceStartNotAllowedException` to `Error` + a visible notification when possible.
- On API 33+ without `POST_NOTIFICATIONS`, the FGS still runs; the app warns that the notification may be hidden.
- The notification is the only place a resolver name is exposed; no qnames, no tokens, no IPs beyond the resolver name.

### 2.6 Network changes

- Register `ConnectivityManager.registerDefaultNetworkCallback` when connected; also listen to `onCapabilitiesChanged`.
- On any change:
  1. call `NativeEngine.onNetworkChanged(handle)` (flush pools, bump network epoch, clear in-flight idle sockets);
  2. set state `Reconnecting` if the default network is lost;
  3. update notification text ("Waiting for network…");
  4. when the network returns, real queries recover; state returns to `Connected`.
- Do **not** tear down the TUN for a Wi-Fi↔cellular switch. Routes remain valid; only upstream sockets/pools change.
- If the engine cannot recover within **30 s** after a network change, transition to `Error`, stop the VPN (visible failure, no silent fallback), and offer Retry.
- No direct use of `setUnderlyingNetworks` by default: leaving it `null` lets the platform follow the default network, which is correct for DNS-only mode (assumption to validate on the A22; `[OPEN]` whether OEM handover needs it).
- Network callbacks are also used to re-evaluate Private DNS warnings (`SECURITY.md` §4.2).

### 2.6.1 Private DNS interaction and user guidance

- `[VERIFIED PLATFORM]` Android applies per-network Private DNS configuration (Automatic/Opportunistic or strict hostname) to VPN networks with the INTERNET capability; AOSP sends the network's DNS servers/tlsName/tlsServers to `netd`. `VpnService` offers no API to read, set, or disable Private DNS, and AetherDNS never modifies system settings.
- **Automatic/Opportunistic:** the platform may attempt opportunistic DoT (TCP/853) to the advertised servers — the synthetic virtual DNS addresses. Those packets match the destination route and reach the TUN, where non-UDP is dropped; depending on platform fallback the system may fall back to plaintext UDP/53 (captured) or fail/delay validation. Exact A22/One UI behavior `[UNVERIFIED]` (M2/M4 test).
- **Strict hostname:** the platform requires validated DoT to the user-chosen Private DNS server and does not fall back to plaintext; that traffic is not the virtual DNS path and is not intercepted by AetherDNS. It may fail or bypass the selected upstream; the app must not claim system DNS is captured in strict mode.
- **Guidance in Settings/Onboarding/Diagnostics:** instruct the owner to set Private DNS to **Off** (or use only an Automatic behavior proven on the A22) for the system-DNS interception guarantee. Show an advisory warning if strict/automatic Private DNS is detected via best-effort `Settings.Global` read (may be restricted by OEM; advisory only, not a security control). Never promise DoT/DoH interception or that Private DNS can be bypassed.
- App-embedded DoH/DoT/DoQ remains outside AetherDNS in every mode. Exact observed behavior for Off/Automatic/strict must be recorded in `TESTING.md` M2/M4 device results before support claims are published.

### 2.7 Revocation

```kotlin
override fun onRevoke() {
  orchestrator.stop(reason = REVOKED)   // sets desired=Disconnected, stops engine, closes TUN
  stopForeground(STOP_FOREGROUND_REMOVE)
  stopSelf()
  super.onRevoke()
}
```

- Overriding `onRevoke` is required: the default implementation calls `stopSelf()` but leaves orchestration to `onDestroy`; AetherDNS tears down explicitly and marks `Revoked` so the UI can explain that another VPN or the system revoked access.
- `desiredState` is set to Disconnected; a revoked VPN is **not** auto-restored until the owner acts (avoids fighting another VPN).
- No notification spam: the ongoing notification is removed; the UI shows the revocation reason on next open.

### 2.8 Process recreation, sticky, boot, always-on

- Persisted `service_state` contains: `desired` (Connected/Disconnected), `activeResolverId`, `fallbackIds`, `configHash`, `updatedAt`.
- On `ACTION_RESTORE` / null intent:
  1. read desired; if not Connected → `stopSelf()`;
  2. load + validate config snapshot; if invalid → `Error(CONFIG_INVALID)`, clear desired, notify;
  3. start exactly as §2.3 (no hardcoded fallback resolver — the reference's boot bug is explicitly avoided).
- `START_STICKY` gives the system a chance to recreate the service after a kill; Android may still decline due to background/FGS restrictions. The reliable paths are:
  - OS **always-on VPN** (owner opt-in; the system starts the service),
  - `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED` (best-effort; exemptions vary by version/OEM),
  - owner opening the app (foreground, allowed).
- `BootReceiver` checks `autoStartOnBoot` **and** `desired == Connected` **and** a valid snapshot; it catches `ForegroundServiceStartNotAllowedException` and records a non-fatal event. It never starts with default/empty config.
- On app launch, `VpnController.reconcile()` compares persisted desired state with the actual service state; if desired=Connected and not running, the UI offers a one-tap Restore (foreground start) instead of silently starting.
- No config is stored in WebView storage; all state is native, fixing Phase 0's `CapacitorStorage` vs `localStorage` mismatch.

### 2.9 Stop and restart semantics

- **Stop:** set state Stopping → engine.stop() (signals, joins ≤ 2 s) → close PFD → stopForeground → stopSelf → state Idle; desired=Disconnected.
- **Restart (config change):** if running, perform a controlled teardown then a fresh start; the UI shows Starting. Debounce repeated taps (500 ms) and ignore stale config hashes.
- **Crash:** process death closes the fd; Android restores networking automatically. No orphaned proxy. Desired state remains Connected for restore on next start.
- **Disconnect while Starting:** set a cancel flag; when the start completes, immediately stop; never leave a connected VPN after the owner pressed stop.

### 2.10 Socket protection

- Kotlin callback:

```kotlin
override fun protectSocket(fd: Int): Boolean = protect(fd) // VpnService.protect(int)
```

- Rust calls it **before** `connect()` for every UDP/TCP/TLS socket. If false, the connection fails (`PROTECT_FAILED`); no retry without protection.
- DoH bootstrap sockets, DoT sockets, internal TCP fallback, and UDP sockets all use the same factory.
- The TUN fd itself is never protected (it is the VPN interface).
- `[VERIFIED]` Android's `VpnService.protect(int)` is public since API 14; the reference's late `protect()` for TLS (Phase 0 F-05) is corrected by construction.

### 2.11 IPv4/IPv6

- Dual-stack by default; IPv6 can be disabled in Settings (top-level config `ipv6`).
- The engine handles IPv4 and IPv6 client packets addressed to the enabled virtual DNS constants and upstream bootstrap; it never assumes the underlying network has a family.
- Happy-eyeballs for connection transports (250 ms stagger) with the same hostname verification for every bootstrap IP (`NETWORKING.md` §12.4).
- `ipv6=false`: IPv4-only virtual DNS configuration plus `allowFamily(AF_INET6)`; ordinary IPv6 app traffic and IPv6 DNS bypass the VPN rather than being blocked. Config validation requires every resolver to retain at least one IPv4 address.
- On v6-only/NAT64 networks keep `ipv6=true`; `10.111.222.1` is still configured but the engine prefers/falls back per available upstream family; `[UNVERIFIED]` until tested on A22.

### 2.12 State synchronization

- `VpnController` is a process singleton with `StateFlow<VpnState>`; the service updates it on every transition; UI collects it.
- `VpnController.connect/disconnect/restart` send explicit intents to the service and return immediately; the UI state changes only through the flow.
- If the service is not running and desired=Connected (process was killed), `reconcile()` exposes `NeedsRestore` rather than pretending to be connected.
- No broadcast receivers, no Binder, no cross-process state; all within the app process.

### 2.13 Failure handling summary

| Failure | Detection | User-visible result | Desired state |
|---|---|---|---|
| Consent denied | Activity result | PermissionRequired + rationale | Disconnected |
| `establish()` null | Builder | Error(TUN_ESTABLISH_FAILED) | Disconnected |
| FGS start denied | try/catch | Error(ENGINE_START_FAILED) + notification if possible | Disconnected |
| Engine start error | JNI return/state | Error(code) | Disconnected |
| Engine fatal | onState(FATAL) | Error(INTERNAL); VPN stops (no silent proxy) | Disconnected |
| Network loss | callback | Reconnecting → Connected or Error after 30 s | Connected (unless timeout) |
| Revocation | onRevoke | Revoked | Disconnected |
| Process kill | new process | Restore banner / auto restore | persisted |
| Invalid persisted config | validation | Error(CONFIG_INVALID) | Disconnected |

---

## 3. Android 13–16 compatibility matrix

**Primary device:** Samsung Galaxy A22, Android 13 (API 33), arm64-v8a. `minSdk 33`; no API 26–32 code paths. Android 14–16 behavior is designed for (manifest type, guarded starts, targetSdk 36) but **not hardware-tested**; this is an explicit residual risk (`SECURITY.md` §12, `OWNER_DECISIONS.md` O-12).

| API / version | Relevant behavior | AetherDNS handling | Verification |
|---|---|---|---|
| 33 (13) | `POST_NOTIFICATIONS` runtime permission; per-app language; FGS type not enforced; `ServiceCompat.startForeground` | Request notification permission; warn on denial; per-app locale via AppCompat; guarded `startForeground` | **Physical device (Galaxy A22)** |
| 34 (14) | FGS type required; `specialUse` + `FOREGROUND_SERVICE_SPECIAL_USE`; receiver export rules | Manifest type + subtype property; guarded `startForeground`; `exported=false` receivers | Code review/static manifest tests only (no device) |
| 35 (15) | 16 KB page-size support for native libs; edge-to-edge enforced; FGS refinements | 16 KB-aligned arm64 `.so` with linker flags; `enableEdgeToEdge`; guarded FGS | Host `llvm-readelf` alignment gate + code review; no API 35 device |
| 36 (16) | Target 36; predictive back default; latest FGS/background rules | `targetSdk 36`; predictive back; re-audit FGS/background at bootstrap | Code review only; no API 36 device |
| OEM (One UI) | Battery savers, autostart managers, background limits | Diagnostics guidance; no reliance on sticky restart; always-on VPN documented | Physical A22 |

`[OPEN]` Android 14–16 behavior changes must be re-checked against official docs when pinning toolchains at M0; this table is a design baseline, not a claim of platform testing.

---

## 4. Platform vs Rust responsibilities (authoritative split)

| Layer | Owns | Must not do |
|---|---|---|
| Compose/ViewModels | Presentation, navigation, input validation UX | Parse DNS, touch TUN, hold service references |
| Repositories | Persistence, schema validation, import/export | Start VPN, create sockets |
| `VpnController` | Command intents, process state, reconciliation | Parse packets, manage engine threads |
| `AetherVpnService` | Consent, Builder, TUN fd, FGS, notification, network callbacks, revocation, persistence | Parse DNS or IP packets |
| `NativeEngine` (Kotlin, `:app`) | JNI call marshalling, handle lifecycle, state mapping | DNS logic, socket I/O |
| `aetherdns-ffi` | C ABI/JNI boundary, callbacks, handle table, panic containment | Android APIs beyond callbacks |
| `aetherdns-core::tun` | Packet parse/build, TUN read/write | Android lifecycle, notifications |
| `aetherdns-core::resolver` | Query lifecycle, cache, coalescing, ordered failover, limits | TLS/HTTP details (delegated) |
| `aetherdns-core::transport` | UDP/TCP/DoT/DoH, TLS, pools, protect-before-connect | UI, config persistence |
| `aetherdns-core::proto` | DNS wire format, validation, EDNS, truncation | Network I/O |
| `aetherdns-core::config` | Config schema validation | UI, sockets |

No layer may "reach across" these boundaries; the only cross-boundary calls are `protect(fd)`, `onState`, `onLog`, and the seven FFI functions in §5.3.

---

## 5. Android ↔ Rust integration

### 5.1 Options comparison

| Criterion | Direct JNI (Rust implements JNI symbols, logic in same crate) | UniFFI | **C ABI + handwritten JNI shim (chosen)** |
|---|---|---|---|
| Coupling of core to JVM | High | Medium (generated) | **Low** (core is pure C ABI) |
| Host-testable core | Poor | Medium | **Excellent** |
| Kotlin dependencies | None | Generated runtime + JNA | **None** |
| Build/codegen complexity | Low | High (uniffi-bindgen, UDL/proc macros) | **Low** |
| Callback ergonomics | Manual | Good | **Manual but tiny (3 callbacks)** |
| Safety | Manual `unsafe` | Generated, safer | Manual `unsafe` confined to `aetherdns-ffi` |
| 16 KB / packaging concerns | None extra | JNA native libs need alignment | **None extra** |
| CI reproducibility | Good | Codegen version coupling | **Good** |

**Decision:** `aetherdns-ffi` exposes a **handwritten `extern "C"` ABI**; a thin **JNI shim implemented in the same crate** (using the `jni` crate) converts JVM strings/objects and calls the C ABI. The C ABI is the stable, host-testable boundary; the JNI shim is small and contains no DNS logic. `[DECISION]` ADR-003. There is no iOS or cross-platform target; C ABI is kept for host testability and hot-swap of the JNI shim, not for future iOS.

### 5.2 Layering

```
Kotlin NativeEngine (external fun, :app app.aetherdns.native)
        │ JNI symbols (app_aetherdns_native_NativeBridge_*)
        ▼
aetherdns-ffi::jni_shim  ── converts jstring/GlobalRef, attaches threads
        │ C ABI calls
        ▼
aetherdns-ffi::c_api    ── handle table, panic containment, callbacks
        │ safe Rust
        ▼
aetherdns-core::{resolver, tun, transport, proto, config}
```

### 5.3 API surface (seven functions)

Kotlin (in `:app`, package `app.aetherdns.native`):

```kotlin
object NativeBridge {
  init { System.loadLibrary("aetherdns_core") }

  external fun nativeCreate(configJson: String, callbacks: NativeCallbacks): Long
  external fun nativeStart(handle: Long, tunFd: Int): Int
  external fun nativeStop(handle: Long)
  external fun nativeDestroy(handle: Long)
  external fun nativeGetStats(handle: Long): String
  external fun nativeGetLastError(handle: Long): String
  external fun nativeOnNetworkChanged(handle: Long)
}

interface NativeCallbacks {
  fun protectSocket(fd: Int): Boolean          // called from Rust socket threads
  fun onState(state: Int)                      // 0 Created,1 Starting,2 Ready,3 Degraded,4 Stopped,5 Fatal
  fun onLog(level: Int, eventCode: String, message: String)
}
```

C ABI (the stable contract, also used by host tests):

```c
typedef struct AetherEngine AetherEngine;

typedef struct AetherCallbacks {
  void* ctx;
  bool (*protect_socket)(void* ctx, int fd);
  void (*on_state)(void* ctx, int state);
  void (*on_log)(void* ctx, int level, const char* event_code, const char* message);
} AetherCallbacks;

AetherEngine* aether_engine_new(const char* config_json, AetherCallbacks cb,
                                char* err_buf, size_t err_buf_len);
int  aether_engine_start(AetherEngine* e, int tun_fd);
void aether_engine_stop(AetherEngine* e);
void aether_engine_destroy(AetherEngine* e);
char* aether_engine_stats_json(AetherEngine* e);
char* aether_engine_last_error(AetherEngine* e);
void aether_engine_on_network_changed(AetherEngine* e);
void aether_free_string(char* p);
```

Rules:

- `nativeCreate` runs on `Dispatchers.IO`; it parses config (≤ 64 KiB), allocates the handle, stores a JVM `GlobalRef` to callbacks and the `JavaVM`.
- `nativeStart` returns `0` once the runtime/TUN reader is launched; readiness arrives via `onState(Ready)`. Kotlin waits up to 5 s.
- `nativeStop` is idempotent, cancels tasks, signals the TUN reader via an eventfd/poll, joins threads (≤ 2 s), and leaves the handle valid for stats/destroy.
- `nativeDestroy` stops if needed, releases the callback GlobalRef, invalidates the handle, and frees memory. Kotlin calls it from `Closeable.close()` on `Dispatchers.IO`.
- `nativeOnNetworkChanged` is fire-and-forget; it flushes pools and bumps the network epoch, never blocks the caller.
- No `nativeUpdateConfig`; a resolver/IPv6 change restarts the service/TUN (routes change).

### 5.4 Data crossing the boundary

| Data | Direction | Format | Limits |
|---|---|---|---|
| Config | Kotlin → Rust | UTF-8 JSON, `schema: 1` | ≤ 64 KiB, strict schema, unknown fields rejected |
| Stats | Rust → Kotlin | UTF-8 JSON | ≤ 16 KiB, parsed with bounds, unknown fields ignored (forward-compatible) |
| Log events | Rust → Kotlin | level + event code + short message | code ≤ 48 chars, message ≤ 512 bytes, no qnames by default |
| Error | Rust → Kotlin | int code + message string | message ≤ 1 KiB, redacted |
| TUN fd | Kotlin → Rust | borrowed `int` | valid for the engine lifetime; never closed by Rust |
| Protect result | Kotlin → Rust | `bool` | synchronous |

Config JSON contains resolver metadata (host, addresses, path) and `ipv6`, **never secrets at rest**. A DoH token/userinfo is stored encrypted by `SecretStore`, decrypted only at service start, and resolved by Kotlin into `dohPath` in the in-memory config JSON handed to Rust. Rust never logs, persists, or returns it; it is not part of the persisted config snapshot or diagnostics export.

### 5.5 Threading and JNI attachment

```
Kotlin IO thread ──nativeCreate/Start──▶ Rust
Rust TUN reader thread ──read/poll──▶ engine
Rust Tokio worker 1/2 ──upstream I/O──▶ callbacks (protect/onState/onLog)
Rust writer thread ──write(fd)──▶ TUN
Kotlin main/UI ◀──StateFlow── VpnController ◀──onState── JNI
```

- The `JavaVM` is stored globally (once) in `aetherdns-ffi`.
- Every Rust thread that may call back attaches with `attach_current_thread_permanently()` at thread start and detaches on exit; `get_env()` retrieves `JNIEnv` per call. No `JNIEnv` is stored in a `Send` struct.
- `protectSocket` is synchronous and must return quickly (`VpnService.protect(fd)`); it is called from the socket-creating thread before connect. If the JNI call throws, it is treated as `false` and the connection aborts.
- `onState`/`onLog` enqueue into Kotlin-side `Channel`/ring buffer; they must not block. Rust truncates strings before calling.
- The callback object is a `GlobalRef` held by the handle; it is deleted in `nativeDestroy` after threads join. No callback can occur after destroy (handle state check + join ordering).
- Avoid per-query JNI: only state transitions and log events cross; stats are polled at 1 Hz.

### 5.6 Error propagation

Native result codes:

| Code | Name | Meaning | Kotlin mapping |
|---|---|---|---|
| 0 | OK | Success | — |
| 1 | INVALID_CONFIG | JSON/schema/semantic error | `CONFIG_INVALID` |
| 2 | ALREADY_RUNNING | start on running engine | idempotent no-op (not an error) |
| 3 | NOT_RUNNING | stop/destroy on stopped/stale handle | idempotent |
| 4 | TUN_IO | fd read/write failed | `TUN_ESTABLISH_FAILED`/`INTERNAL` |
| 5 | RUNTIME | Tokio/runtime setup failed | `ENGINE_START_FAILED` |
| 6 | PANIC | caught panic | `INTERNAL` |
| 7 | PROTECT_FAILED | callback returned false | `PROTECT_FAILED` |
| 8 | RESOURCE_EXHAUSTED | limits hit | `RESOURCE_EXHAUSTED` |
| 9 | UNSUPPORTED | protocol/mode not implemented | `CONFIG_INVALID` |

- `nativeStart` returns the code; detailed context is available via `nativeGetLastError`.
- Asynchronous failures are delivered via `onState(Fatal)` + `onLog`; Kotlin maps them once (`ErrorMapper`).
- Kotlin wraps all external calls in `runCatching` but never swallows `UnsatisfiedLinkError` (fatal build/ABI mismatch → crash report + clear error, not silent).

### 5.7 Ownership and memory

| Resource | Owner | Lifetime | Free |
|---|---|---|---|
| `ParcelFileDescriptor` (TUN) | Kotlin service | connected | `close()` after `nativeStop` |
| `AetherEngine` handle | Kotlin `NativeEngine` | create → destroy | `nativeDestroy` |
| Callback `GlobalRef` | Rust handle | create → destroy | delete in destroy |
| Rust threads/runtime/sockets | Rust engine | start → stop/destroy | joined/dropped |
| Config/stats strings | Rust → Kotlin copied | call scope | `aether_free_string` after copy |
| Cache/pools | Rust | engine | dropped on stop/destroy |

- Rust never frees Kotlin memory and vice versa.
- JNI local references are deleted promptly (or the shim uses `with_local_frame`), preventing local-ref table overflow during log bursts.
- Stats/error strings are copied to Kotlin `String`; Rust frees its allocation immediately after the JNI conversion.
- Handle validation uses a generation counter; a stale handle returns `NOT_RUNNING`, never dereferences freed memory.
- No `static mut`; all globals are `OnceLock`/`Mutex` with documented invariants.

### 5.8 Shutdown semantics

1. Kotlin (service actor) sets state Stopping and calls `nativeStop(handle)` on IO.
2. Rust: set cancel token → `eventfd` wake → stop accepting new queries → cancel in-flight with deadline → close upstream pools (TLS close_notify best-effort) → TUN reader exits poll loop → writer drains/aborts → runtime shutdown (≤ 2 s) → join.
3. `nativeStop` returns; Kotlin closes the `ParcelFileDescriptor`.
4. Kotlin calls `nativeDestroy` (or `NativeEngine.close()` does both) → callback ref released, handle invalidated, memory freed.
5. If join times out: log `STOP_TIMEOUT`, detach the runtime without touching the fd, close the fd (the kernel closes sockets), and mark the engine destroyed; no further callbacks. Last-resort path with a counter, tested under fault injection.
6. `onDestroy`/`onRevoke` call the same orchestrator; operations are idempotent and serialized.

---

## 6. Sequence diagrams

### 6.1 Connect

```
Owner → DashboardViewModel: connect
DashboardViewModel → VpnController: connect(active config)
VpnController → VpnService.prepare: consent?
  ├─ non-null → Activity consent → result
  └─ null
VpnController → ServiceStateStore: desired=Connected
VpnController → AetherVpnService: ACTION_START(configHash)
AetherVpnService → AetherVpnService: startForeground(SpecialUse)
AetherVpnService → Builder: addresses/DNS/routes → establish()
AetherVpnService → NativeEngine: create(config), start(fd)
NativeEngine → Rust: spawn TUN reader/writer + Tokio
Rust → NativeCallbacks: onState(Ready)
AetherVpnService → VpnController: Connected
VpnController → UI: StateFlow update
```

### 6.2 Query (DNS-only mode)

```
App → 10.111.222.3:53 (or fd00::3:53) → kernel → TUN
Rust TUN reader → validate → DNS parse → cache? (M3+)
  ├─ hit → shape → writer → TUN → app
  └─ miss → select primary/fallback → protect(fd) → send (UDP/DoT/DoH)
       → validate response → cache (M3+) → shape → writer → TUN → app
```

### 6.3 Stop / revoke

```
Owner/notification/system → ACTION_STOP / onRevoke
Service actor → state Stopping/Revoked
→ NativeEngine.stop: cancel, wake, join
→ close PFD
→ stopForeground / stopSelf
→ VpnController state Idle/Revoked
→ desired=Disconnected
```

---

## 7. Testability hooks

- `DnsEngine` Kotlin interface abstracts `NativeEngine`; the service depends on `EngineFactory`, enabling a fake engine for lifecycle/state tests.
- The pure state machine (`VpnStateMachine`) is a plain Kotlin class with no Android types; fully unit-tested on the JVM.
- Timeouts and network changes are injectable (`Clock`, `NetworkMonitor` interface) for deterministic tests.
- Real packet/protocol tests use the Rust engine with fixture resolvers on the host (no Android needed). The Android service/notification path is verified on the owner's API 33 phone with a physical checklist; instrumentation tests are optional, local-only, and **not a CI gate**.
- The native library has no hidden test entry point; tests call the C ABI directly from Rust integration tests, and Kotlin tests use the fake engine.

---

## 8. Open Android questions

1. `[OPEN]` `START_STICKY` vs `START_NOT_STICKY`: chosen STICKY with strict restore; validate on the API 33 phone that sticky/restore + always-on behave acceptably (owner's OS).
2. `[OPEN]` Boot start: confirm `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED` delivery on the owner's One UI/Android 13 phone; always-on VPN remains the reliable path.
3. `[OPEN]` Notification permission denial UX on API 33: confirm FGS still shows the system VPN indicator sufficiently.
4. `[OPEN]` Whether `setUnderlyingNetworks(null)` is sufficient for the A22 during Wi-Fi↔cellular handover with a DNS-only TUN; revisit if handover breaks.
4a. `[OPEN]` A22 Private DNS behavior in Off/Automatic/strict modes (does DNS reach the TUN, does opportunistic TCP/853 to virtual DNS cause delay/failure, does strict bypass/fail), and whether `Settings.Global` Private DNS reads work on One UI; update guidance based on recorded M2/M4 device evidence.
4b. `[OPEN]` A22 virtual DNS/local TUN constants (`10.111.222.1`, `10.111.222.3`, `fd00::2`, `fd00::3`): verify no LAN/phone address collision and that `addAddress`/`addRoute`/`allowFamily(AF_INET6)` behave as expected.
4c. `[OPEN]` A22 client TCP/53 behavior to the virtual DNS address (timeout duration/UX) and IPv6 `ipv6=false` fall-through (`allowFamily`) observation.
5. `[OPEN]` Exact AndroidX/AGP/Compose versions (pin at bootstrap; see `BUILD_AND_CI.md` T-1).
6. `[OPEN]` Per-app VPN and Quick Settings tile are explicitly not scheduled (ADR-017); revisit only with demonstrated need.
