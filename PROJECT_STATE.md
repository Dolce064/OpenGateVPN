# SmartGate VPN development state

- Base: OpenGateVPN (GPL-3.0), original master unchanged.
- v0.1: split tunnel settings and timing; APK and device operation confirmed by owner.
- v0.2: on-device Room attempt history and cached directory, configuration parser validation,
  Bayesian recency-weighted ranking, per-network/IP-family observations, bounded VPN-only
  DNS/HTTPS verification, failed-server filter, and ranking unit tests.
- Verification is UNKNOWN if the app is outside the tunnel, network changes, or the verification
  endpoint fails. This release does not force inclusion of the VPN app in split tunneling.
- No public server sweep, no custom backend or telemetry collection.
- Known remaining work: full configuration allowlist/security review, independent endpoint
  identity across same-IP profiles (the base UI still selects one row per IP),
  long-session quality and drop metrics, network-change ranking refresh, broader failure
  attribution, calibration, automatic candidate failover and full device testing.
- Target, not guarantee: 95% first attempt, 99% with retry, P50 1–3 seconds.
- Next: validate v0.2 device operation and then improve bounded retries and connection reliability.

## v0.3
- v0.2 APK built and owner checked basic device operation. Sample: 1 handshake in 4 first attempts; 3 authentication failures; successful handshake 3466 ms. Internet verification was not logged before stop.
- Sequential same-country failover, up to three distinct candidates per sequence, 10 s attempt watchdog and 30 s elapsed-time budget; no automatic change of country.
- Network-local cooldown 30 min, stop retrying when no validated physical network or no eligible candidate.
- Single permission/launch path and duplicate request guard; explicit UNKNOWN on canceled or excluded probe, TUNNEL_ONLY on handshake; session duration and early abnormal drop observations.
- Room schema unchanged; new event types in existing observations. Ranking weights remain experimental. Unit tests expanded.
- Existing VPN engine, certificates, encryption, and split routing unchanged. No parallel probes or server sweeps.
- Build and device operation of v0.3 not yet verified; next check failover, cancellation, verified status and session events. Underlying network inference and attribution remain conservative.

## v0.4
- Bounded local diagnostics (last 400 entries), persisted asynchronously in private no-backup storage. Last Java/Kotlin uncaught exception stack saved separately; native crashes and abrupt kills may not produce this stack, and queued log writes may be lost.
- SAVE LOGS via Android document picker and COPY include app-only diagnostics and last crash stack; CLEAR removes both local histories. Export is user-initiated; no automatic upload. Server endpoints and timestamps can appear in logs; review before sharing. Exported files must be deleted separately.
- Typed engine statuses, fixed DISCONNECTED string fallback, network-change debounce and reranking without forcibly switching an active tunnel, recent repeated local-failure penalty, cached successful config validation during process lifetime.
- Retained v0.3 timing limits and encryption: existing measurements are too sparse to justify reducing handshake timeouts. No first-attempt success or speed improvement claimed yet. Device and build validation pending.

## v0.5-alpha.1 (internal)
- Disable automatic backup and exclude all supported private storage domains for legacy backup, cloud backup and device transfer.
- Release builds require explicit local release signing credentials and keystore; debug builds remain unchanged. No release key generated or uploaded.
- Validate available selected apps before launch; keep saved selections intact. Empty include mode is rejected both before launch and during TUN setup, with no fallback to the VPN app. Deleted exclude selections are ignored until reselected/reconnected; actual device behavior still needs testing.
- Unit tests for routing selection and static backup/signing checks. CI checks the release signing guard in the absence of a key. No claim of device routing or OEM backup verification.
- Pending: alpha.2 service ownership and generation handling, final config validation, later alpha stages, physical-device and release signing verification.

## v0.5-alpha.2a (internal, partial lifecycle stabilization)
- Alpha.1 CI completed successfully (run 49665859556); device backup and routing checks remain open.
- Notification disconnect and system permission revoke now emit explicit stop events; UI controller cancels pending attempts/retries without issuing an extra stop command. Internal disconnect used by switching/retry remains separate.
- Retain the native process Runnable for replacement handling; scope management socket shutdown to its own instance, remove stale HOLD callbacks, release HOLD using scheduled delay rather than blocking sleep, and shut down the service command thread on destruction.
- Fix notification's Activity target.
- This is not complete generation fencing or service-owned connection control. Delayed callbacks, stop during queued startup, notification pause/resume, recovery after Activity destruction, process termination confirmation and process-death behavior still require follow-up. No real device verification claimed.

## v0.5-alpha.2b (internal)
- Alpha.2a CI succeeded (run 49667289146).
- App profile UUID gates management and native exit events at source; queued UI events retain original generation. Stop invalidates generation; service commands carry a separate monotonically increasing execution epoch.
- Command worker waits for process and management thread termination before replacement, refuses replacement on stop timeout, and serializes process-exit cleanup. Existing timeout budget and encryption unchanged.
- Connection controller now has process scope instead of Activity scope; this preserves ongoing state, retry and history across Activity recreation, not Android process death. Recovered existing connected state is treated as untracked, not verified; no auto-retry of untracked dropped session.
- Three generation-gate regression tests added. They are isolated unit tests, not proof of complete engine lifecycle correctness.
- Still open: service-owned controller, complete process-death recovery, notification soft pause/resume, exact request/session IDs beyond profile generation, platform/engine integration tests and stop-timeout behavior on device. No device testing claimed.

## v0.5-alpha.3 (internal)
- Alpha.2b CI succeeded (run 49669659845).
- Verification has a 6.5 s monotonic decision deadline covering VPN visibility, DNS and HTTPS; API 29+ uses cancellable DnsResolver, older Android uses bounded blocking DNS worker. HTTPS uses bounded worker and best-effort asynchronous disconnect on cancellation. Late results discarded. Worker limits prevent unbounded queued probes; a stuck legacy call may persist and subsequent probes may return UNKNOWN.
- Applied routing and profile generation captured in attempt ticket. Probe requires same active VPN and same observed physical network; changed/unknown starting network not credited in history. Immediate observed network changes invalidate in-flight and completed verification, with separate debounced ranking. No additional endpoint or automatic server sweep.
- IP family classification requires non-link-local address and default route. This does not establish actual IPv4/IPv6/DNS leakage protection.
- Attempt/sequence deadline includes local startup; late connection success rejected. Timeout and unexplained teardown are UNKNOWN rather than attributed server failure; explicit auth failure remains conditional on consistent validated network. Local engine stop timeout cancels retry.
- Added three pure unit tests for deadline and generation/network rejection. Device DNS cancellation, rapid transitions, actual routing and service stop behavior still need integration testing. 30 s is connection attempt budget, not a guaranteed end-to-end limit including permission, verification and engine shutdown.
- Remaining: final configuration policy, service ownership and process-death recovery, data consistency/expiry, performance diagnostics and physical-device/release verification.

## v0.5-alpha.4 (internal)
- Alpha.3 CI succeeded (run 49674996036).
- Room v2 migration retains records, adds attempt identity and startedAt; timeMs now records the event occurrence before asynchronous storage. Historical v1 occurrence times are only approximations (original start time). Export schema enabled; SQL migration preservation test added. Full Room on-device migration test still pending.
- Cache uses an atomic joined read. Entries older than 6 hours are logged as stale and refreshed; 24-hour-old or future-dated cache is not restored for new connections. Existing sessions are not interrupted. New launches/resumes require a nonexpired directory.
- Validate configurations before selecting one per IP. Independent same-IP profile UI is still not implemented. Cancellation is propagated.
- Correct even-sized median, long abnormal drop accounting, newer handshake state, cross-network verification state and repeated-failure penalty; unknown ping sorts last. Failure expiry schedules reranking. Core weighting and half-life settings retained pending measurement.
- Rank publication serialized with directory generation/network checks; attempt identity saved before a directory refresh can remove a server. Startup prunes old history. History deletion DAO exists but no user-facing deletion UI yet.
- Six new unit tests and a SQLite migration SQL check added. Source/CI checks do not establish real-device behavior. Remaining: alpha.5 diagnostics and measurement, final configuration policy, full service ownership and recovery, notification pause/resume, integration tests and release verification.

## v0.5-alpha.5 (internal)
- Alpha.4 CI succeeded (run 49679616522), including SQLite SQL migration check, debug unit tests and APK assembly. Room on-device migration is not yet verified.
- Traffic rate uses differences in cumulative engine counters divided by actual monotonic sample intervals. Live generation-tagged listener has no cached replay. First sample/reset shows unknown rate; obsolete callbacks are discarded. Connection screen displays cumulative MiB for current engine counter epoch.
- Diagnostics keeps at most one pending latest snapshot plus one active write, scheduled at 350 ms intervals. CLEAR supersedes queued older snapshots; an in-progress write or abrupt process death before the next snapshot commits may temporarily leave older data on disk. Existing crash stack path remains separate. No automatic upload.
- Local PHASES logs record first occurrence of each measured milestone: validation, parsing, profile storage, service request/receipt/command start, prior engine stop, native launch, management readiness, config delivery, engine states and TUN setup. Sequence timing includes preceding retries but begins after permission on ordinary launch; DNS/HTTPS measurements retained. No claimed speedup; actual device timing still needed. TUN timing includes setup around openTun, not solely builder.establish.
- Four pure regression tests added (rates, counter reset, latest snapshot coalescing and clear ordering).
- Remaining before release: final external configuration policy, full service ownership/process-death recovery, notification pause/resume, integration/device routing and migration checks, release signing/ABI compatibility, statistical calibration and measured performance. Alpha.5 is not the final release.

## v0.5-RC.1 (release candidate; not production certified)
- Alpha.5 CI succeeded (run 49688997340). Kept the working Gradle repository order and bounded HTTP 429 retries.
- Directory profile allowlist rejects unknown directives, file-backed credentials/certificates, nested configuration, ambiguous quoting, unsupported cipher/digest choices and malformed inline blocks. Revalidates restored cache as well as new fetch and launch. This is a conservative subset, not a general OVPN importer, certificate-chain auditor, or server-push security audit. Some previously accepted Gate profiles may be rejected. Representative syntax tests use synthetic certificate text; actual certificate verification is still done by OpenVPN.
- Recovery policy deliberately fails closed to a new explicit connection rather than silently reusing stale profile/routing state after process death. No legacy periodic keepalive revival or sticky/always-on automatic restoration. A private boolean marks interrupted service sessions; no additional config or credential copy. This is a deliberate tradeoff: automatic reconnection after Android process death/always-on recovery is not implemented. The controller remains process-scoped rather than fully service-owned.
- Notification pause, resume and disconnect intents carry the originating live generation; pause/resume also require the corresponding receiver. Existing notification soft pause now has explicit UI state and resume deadline; no claim that paused traffic bypasses VPN. App's existing hard pause remains distinct. Resume checks original profile freshness, not a newly refreshed directory timestamp. Resumed existing engines are unverified and not credited as new successful attempts. Stop timeout and unexpected service destruction surface explicitly instead of silently retaining a connected display.
- Fixed app hard-resume attempt deadline initialization and preserved original config age across pause. No raw config exception message logged by the app launch failure path.
- Three additional pure profile policy regression tests. CI covers build/unit tests and previous privacy/migration/signing checks. These do not constitute device-level integration, Android lockdown/always-on compatibility, actual VPN Gate directory acceptance, service ownership, native engine pause/resume, process-death or Room migration certification. Real-device and release-signing/ABI verification remain necessary before a production claim.

## v0.5-RC.2 (idle power optimization)
- RC.1 cold-start hotfix CI succeeded (run 49691940386). Preserve initialization ordering and previous security/routing/retry policy.
- Traffic notifications now refresh at most every 10 seconds while the device is interactive and every 60 seconds otherwise, on existing bytecount callbacks; actual state transitions remain immediate. Same-channel updates use NotificationManager.notify rather than repeating startForeground; initial foreground entry and channel changes still call startForeground. Track/reset notification channel when stopping. Native counter interval remains 2 seconds; no additional timer or wake lock.
- Register UI live traffic listener only while at least one MainActivity is started; remove it when the last Activity stops. Queued stale callbacks are rejected. On reopening, use fresh cumulative counters; first rate unknown until the next valid sample. The engine and notification actions remain independent of Activity visibility.
- Three pure notification timing tests (including the long idle interval). This is a reduction in periodic application work, not a measured battery or temperature improvement. Device power accounting, real notification behavior, and actual screen-off behavior require controlled physical-device checks. Compose rendering lifecycle, engine keepalives, encryption, verification and split tunnel behavior were not redesigned.
