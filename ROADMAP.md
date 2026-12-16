# MeteoOne Roadmap

The roadmap is milestone-driven. `main` should remain releasable after the Android project is bootstrapped.

Release policy across milestones: every version selected for release produces a signed APK and signed AAB from one reviewed source SHA and publishes both as the only binary assets of a GitHub Release. Manual APK testing is optional for creating a GitHub Release. Version names are always numeric major.minor.patch without channel suffixes. Testing-phase releases (0.x.y) stay GitHub-only and are marked in release metadata, not in version names; RuStore publication starts only when a stable release is intentionally selected for the store. Before any RuStore AAB upload, the APK from that same GitHub Release must pass manual device acceptance testing; if the APK fails, do not upload its AAB.

## Development priorities

Follow the strategy in [AGENTS.md](AGENTS.md) and the [forecast quality protocol](docs/research/FORECAST_QUALITY.md).

1. P0: complete #303 physical M4 acceptance and reliable autonomous accumulation of real verification evidence; preserve the equal-weight fallback.
2. P1: quantify delivered forecast skill against individual models and the equal-family baseline; improve observation availability, especially precipitation, only with valid evidence.
3. P1: harden refresh latency, network traffic, memory, storage and battery usage on Android; preserve a responsive offline-first experience.
4. P1: complete M6 and ship a stable M7 release as soon as the acceptance gates are met. Do not make universal superiority or continuous adaptive-weight activation a prerequisite for a safe, useful 1.0.
5. P2: pursue post-1.0 product expansion only after stable delivery; evaluate features by user value, data availability and resource cost.

## M0 — Foundation and research

- repository governance and security baseline;
- Android project bootstrap;
- canonical forecast domain model;
- provider/model separation;
- research harness for ECMWF, ICON, GFS, and MET Norway;
- initial 0–6 h, 6–24 h, 24–48 h, and 48–72 h backtests;
- architecture decision records;
- CI for build, tests, lint, dependency review, and security scanning.

Exit: reproducible project build and evidence-backed initial fusion strategy.

## M1 — Forecast core

- current-location acquisition with manual fallback;
- provider adapters and normalization;
- direct official-source adapters for NOAA/NCEP GFS, ECMWF IFS Open Data, and DWD ICON Open Data;
- retain Open-Meteo as a fallback, normalization, and cross-check provider path;
- preserve provider provenance separately from model-family identity so duplicate delivery paths never become duplicate fusion votes;
- provider fallback and cross-check orchestration;
- hourly forecast through 72 hours;
- robust fusion without ML;
- qualitative model agreement;
- graceful partial-provider failure;
- domain and mapper tests.

Exit: reliable forecast engine independent of UI.

## M2 — Offline-first data layer

- Room as the local source of truth;
- DataStore settings;
- cache freshness policy;
- stale-cache fallback;
- repository flows;
- provider rate-limit and retry policies.

Exit: app can start and remain useful without network access.

## M3 — Product UI

- onboarding and location permission flow;
- current conditions;
- hourly forecast;
- three-day summary;
- model comparison;
- settings and attribution;
- Russian and English localization;
- light/dark and adaptive layouts;
- accessibility baseline.

Exit: feature-complete pre-release Android app.

## M4 — Verification engine

- persist forecast runs and lead times;
- ingest observations;
- temperature, pressure, wind, and precipitation metrics;
- model bias and skill by location/region, season, parameter, and lead time;
- evidence-backed dynamic weights.

Exit (implementation complete): fusion weights are measurable rather than purely heuristic.

**Open M4 maintenance/physical acceptance gate:** [#303](https://github.com/StanleyLl0yd/meteoone/issues/303). Verify the signed Android APK on physical ARM64 hardware, including successful official GRIB decoding, real usable qualified WIS2 or GHCNh observations, autonomous accumulation of immutable exact runs, real matched samples and correct measured/equal-fallback decisions. Sparse evidence may legitimately retain equal weights; do not lower safety thresholds to force activation. Host/emulator or public test-grid results cannot substitute for physical evidence. Investigate unavailable observations or precipitation separately from algorithm defects; never fabricate samples. Close the gate only with the issue's required privacy-safe evidence. M6 starts after this gate is satisfied.

## M5 - Cancelled: proprietary backend

M5 server infrastructure is cancelled by product decision. No MeteoOne server, API endpoint,
server-native decoder, server-side verification, or provider credential infrastructure is required.
The Android app remains the entire product. The historical M5 branches and issues are not
supported runtime components.

Production continues the completed M1-M4 path: direct HTTPS weather/observation sources,
on-device ecCodes/JNI decoding and model fusion, local guarded verification weights,
and Room/DataStore offline-first storage. See
[Android-only architecture decision](docs/architecture/ANDROID_ONLY_DECISION.md).

Cancelling M5 does not start M6.

## M6 — Beta hardening

- full repository-wide security/privacy and quality audit, preserving all mandatory verification requirements;
- accessibility audit and practical end-to-end usability checks;
- reproducible independent forecast quality evaluation per the forecast quality protocol: fused vs individual families and equal-family baseline, matched coverage, parameter/lead/region strata and explicit limitations;
- improve only demonstrated forecast skill or coverage problems; retain a safe deterministic baseline if improvement is not demonstrated;
- assess GHCNh and precipitation coverage, provider fallback behavior and direct-source vs normalized delivery provenance; consider supplementary eligible observation paths only when evidence warrants;
- measure refresh latency, transferred bytes, peak memory, storage growth and battery impact on representative physical devices; prioritize cached display and bounded, cancellable verification work over historical completeness;
- address failed dependency/toolchain checks without weakening gates;
- release R8 testing;
- 16 KB page-size verification where native code is present;
- device/API compatibility matrix;
- final store metadata and privacy declarations for the later stable store release.

Exit: release candidate quality, completed mandatory audits and device checks, documented forecast quality comparison (including neutral/negative results and limitations), and acceptable measured resource use against documented practical budgets. No unsupported accuracy or confidence claim. Test binaries remain GitHub-only.

## M7 — Stable release and RuStore 1.0

- publish signed APK + signed AAB in the GitHub Release;
- manually install and acceptance-test the APK from the exact stable GitHub Release; this pass is mandatory before the AAB may be uploaded to RuStore;
- complete release notes and final store review;
- configure the stable RuStore signing/store record;
- manually upload the unchanged stable AAB from the GitHub Release to RuStore;
- no repository automation publishes to RuStore.

Exit: stable GitHub release and accepted RuStore 1.0 publication.

## M8 — Post-1.0

- assess an optional 7–10 day forecast extension against actual skill and user value;
- calibrated numeric confidence only with independent calibration evidence;
- saved locations;
- alerts and nowcast;
- widgets and radar;
- additional model families and regional sources;
- adaptive regional/seasonal weighting.

## M9 — Google Play

- reuse the same application identity and app-signing lineage;
- Play App Signing onboarding;
- AAB production release;
- Data Safety and localized store listing.
