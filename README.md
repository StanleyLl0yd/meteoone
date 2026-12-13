# MeteoOne

**Many models. One forecast.**

[Official project page](https://stanleyll0yd.github.io/en/apps/meteoone/)

MeteoOne is an Android weather application that combines forecasts from multiple weather models and providers into one local forecast for the user's current location.

## Product principles

- One clear forecast first; model/source comparison on demand.
- Model and provider are separate concepts.
- Forecast fusion is robust and explainable before any ML is introduced.
- Forecast accuracy, reliability and device efficiency take precedence over feature count; improvement claims require independent matched evidence against individual models and the equal-family baseline.
- Exact user location is not persisted.
- Android-only: the app retrieves forecasts and observations directly and performs all decoding, verification and fusion on the phone.
- Offline-first: cached forecast is shown immediately and explicit refresh never hides usable cached data.
- Partial provider failure must degrade gracefully.
- Confidence is not shown as a calibrated percentage until it is backed by verification data.
- No API provider is allowed to leak transport DTOs into the domain layer.

## Initial scope

MeteoOne 1.0 targets:

- current conditions;
- hourly forecast up to 72 hours;
- three-day summary;
- current-location forecast with manual-location fallback;
- multiple weather models/providers;
- forecast fusion and qualitative model agreement;
- source/model comparison;
- offline cache;
- Russian and English localization;
- RuStore first, Google Play later.

## Distribution

- All new version names and tags use numeric `major.minor.patch` only, without suffixes.
- Android package: `com.sl.meteoone`.
- Testing-phase releases (0.x.y) are GitHub-only and flagged as GitHub prereleases via channel metadata, not version suffixes.
- Current published signed Android-only maintenance prerelease: [`0.4.9`](https://github.com/StanleyLl0yd/meteoone/releases/tag/v0.4.9) (`versionCode = 14`), published 2026-12-13. The source candidate is 0.4.10 (`versionCode = 15`); post-release fixes are delivered through a separately numbered signed release.
- Historical tagged releases remain immutable to preserve binary provenance and the Android upgrade path.
- Stable store distribution begins only at the explicitly selected M7 release (RuStore first, Google Play later).
- Every selected release publishes a signed APK and signed AAB from the same reviewed source SHA.

## Status

M1 Forecast Core, M2 Offline-first Data Layer, M3 Product UI, and M4 Verification Engine are complete. The M5 server backend was cancelled by explicit product decision. MeteoOne is self-contained on Android: there is no proprietary MeteoOne server, backend URL, or dependency on MeteoOne cloud services. Physical v0.4.6 reports confirmed six source paths and three official native GRIB decodes; GHCNh observations and matching on the owner device remain unverified in [#303](https://github.com/StanleyLl0yd/meteoone/issues/303). The v0.4.7 automated public-grid experiment demonstrated real autonomous matching but not physical owner-region acceptance or measured unequal weights. Physical v0.4.7 reports confirmed 47 stored runs, zero usable GHCNh observations and correct equal fallback, with ECMWF official index TLS failures isolated from Open-Meteo ECMWF. Published 0.4.8 adds bounded fair station retry ordering, avoids duplicate complete exact-family downloads and addresses the ECMWF ECC certificate chain. Physical v0.4.8 reports confirm all six source paths and all three native decodes, 49 stored runs, no usable GHCNh observations and correct equal fallback. Physical v0.4.9 again confirmed six source paths and three native decodes, 49 stored runs and zero usable observations; manual refresh took 38.117 s and 2.209 s through content composition, with 38.056 s and 2.179 s inside repository. The 0.4.10 candidate separates historical network catch-up from current forecast publication. Physical M4 acceptance remains open in #303. The published diagnostic prerelease is not changed by subsequent source fixes. Successful UI tests, live public-source JVM probes and host/emulator tests do not establish physical ARM64 acceptance. M6 has not started. Production refresh now composes local verification evidence and may use guarded dynamic model-family weights only when the documented evidence, provenance, recency, materiality, and stability gates pass; otherwise fusion deterministically retains the equal-weight baseline.

See:

- [ROADMAP.md](ROADMAP.md) for milestone sequencing;
- [docs/research/FORECAST_QUALITY.md](docs/research/FORECAST_QUALITY.md) for forecast accuracy and evaluation priorities;
- [PRIVACY.md](PRIVACY.md) for the current alpha privacy policy;
- [docs/release/RUSTORE_ALPHA.md](docs/release/RUSTORE_ALPHA.md) for the retired alpha-store path and current stable-store policy;
- [docs/release/SIGNING.md](docs/release/SIGNING.md) for signing and integrity controls;
- [docs/release/M3_EXIT_REVIEW.md](docs/release/M3_EXIT_REVIEW.md) for the Product UI exit and pre-beta readiness review;
- [docs/release/M4_EXIT_REVIEW.md](docs/release/M4_EXIT_REVIEW.md) for the Verification Engine exit review and production evidence-safety gate;
- [docs/verification/M4_DEVICE_DIAGNOSTICS.md](docs/verification/M4_DEVICE_DIAGNOSTICS.md) for the open physical-device evidence gate;
- [docs/architecture/README.md](docs/architecture/README.md) for architecture;
- [docs/architecture/ANDROID_ONLY_DECISION.md](docs/architecture/ANDROID_ONLY_DECISION.md) for the Android-only architecture decision;
- [docs/branding/BRAND_GUIDE.md](docs/branding/BRAND_GUIDE.md) for brand identity and voice;
- [docs/design/DESIGN_SYSTEM.md](docs/design/DESIGN_SYSTEM.md) for UI implementation rules;
- [docs/branding/APP_ICON.md](docs/branding/APP_ICON.md) for canonical app-icon handling.

## License

No open-source license is granted at this stage. All rights reserved.
