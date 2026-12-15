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
