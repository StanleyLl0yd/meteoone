# M4 device diagnostics: evidence gate #303

This is an explicit, opt-in maintenance diagnostic. It leaves forecast algorithms,
provider selection and storage schemas unchanged. No MeteoOne server or telemetry exists.

## On-device procedure

1. Install a separately authorized signed numbered maintenance APK from reviewed
   source. Verify its checksum and signature. Release [0.4.2](https://github.com/StanleyLl0yd/meteoone/releases/tag/v0.4.2)
   is the published diagnostic baseline, not a build of later fixes. All published
   releases remain immutable.
2. On a physical `arm64-v8a` Android device, select a forecast location.
3. In Settings, tap "Run one diagnostic refresh". This triggers one forecast refresh.
   No diagnostic collection runs when this feature is not explicitly invoked.
4. Inspect the aggregate report. If safe, tap "Copy sanitized report" and attach it
   to #303, preserving version, ABI and UTC timestamp. The clipboard can be accessible
   to other applications depending on Android platform behavior.
5. Never attach raw logs, coordinates, station identities, Room databases,
   HTTP URLs, request payloads, or screenshots exposing the forecast grid.
6. Clear the in-app report and clipboard. Process restart loses the report;
   no diagnostic report is persisted or uploaded.

## Evidence interpretation

- Each source row is the actual attempted provider/model pair. Open-Meteo fallback
  never counts as official GRIB. A successful provider label alone never proves JNI.
- `nativeDecodeSuccesses > 0` counts successful decode invocations, not individual fields.
  Each invocation completes bundled ecCodes/JNI plus at least one usable field semantic binding. `officialGrib=true` additionally requires
  the official provider attempt to succeed.
- Failed source rows may include bounded `stage`, `reason`, and numeric `httpStatus` fields. The first failing stage is preserved; HTTP status is reported only when known, and no response bodies, exception messages, headers or URLs are retained.
- `M4 GHCNh issue` aggregates catalog, station-selection, year-download, year-parse and normalization issues, including recoverable candidate failures. Counts are not station identities or proof of a particular network restriction.
- Exact-run attempted indicates an actual M4 acquisition attempt, not successful
  retrieval. Stored run count is model/run entries, not distinct timestamps.
- GHCNh observations count the selected stored or newly archived station series
  during this refresh, without exposing station identity. Zero is not proof of
  a specific failure mode.
- Sample counts follow QC and matching, grouped by parameter.
- `measured` requires a successful M4 weight policy decision; equal fallback
  provides policy reason categories. No confidence probability is claimed.
- A failed/cancelled refresh cannot satisfy the acceptance gate.

## Post-0.4.2 source maintenance

The #303 investigation found independent source compatibility defects after the
published baseline. #328 selects the shortest explicit NOAA accumulation interval
without changing amount/interval provenance; #329 bounds oversized GHCNh annual
PSV retrieval using stable ranges; #330 permits a narrowly bounded operational DWD
404 fallback without changing M4 exact-run acquisition; #331 handles the measured
current GHCNh catalog layout and excludes unlocatable records without inventing
coordinates.

The [2026-12-04 live JVM probe](https://github.com/StanleyLl0yd/meteoone/actions/runs/47284863946)
processed 38,870 public catalog rows (38,868 locatable, two excluded), selected
five candidates, recovered after a candidate HTTP 404, and normalized 7,996 raw
rows and 829 temperature observations in the recent 30-day window. The same run
completed a 40,362,854-byte annual PSV through ten validated ranges.
This is public-source production Kotlin evidence, not Android device evidence.

Physical-device execution evidence is mandatory to close #303. Host JNI
regressions, translated emulator runs, signed APK integrity and CI remain separate,
insufficient evidence. A subsequent signed diagnostic release requires fresh exact-source verification. Standing owner publication authorization is recorded in #303.

## Timing and transport diagnostics

The opt-in report includes bounded monotonic elapsed milliseconds for M4 preparation, forecast acquisition, fusion and total refresh work (including snapshot storage, excluding mutex wait). M4 preparation and forecast acquisition may overlap, so their durations must not be added to estimate total latency. Durations are capped at one hour. No collection occurs outside the explicit diagnostic refresh. Known transport IO failures are mapped to fixed DNS, connection, timeout/interruption, TLS or protocol categories; unclassified failures remain IO. No exception messages, URLs, network addresses or certificate details enter the report. An IO category is evidence of a failure class, not proof of its root cause.

## M4 preparation failure detail

The 0.4.5 diagnostic report records the stage and fixed exception category of an unhandled M4 preparation failure. Exact-run results distinguish successful acquisitions, failed acquisitions and already-covered captures retained without rewriting. Stored-run count is recorded as soon as history is read; observation count is recorded before matching. No exception messages, stack traces, station identifiers, paths, coordinates or URLs are included. Partial-date retries retain the first captured values for a model/run when all incoming valid times are already archived. The underlying archive still rejects conflicting writes and permits incremental new valid times. No database reset or migration is required. The actual physical failure cause remains unconfirmed until device evidence identifies it.

## GHCNh distribution and absent-file evidence

Version 0.4.6 uses the verified NOAA NODD distribution first with bounded NCEI failover. GHCNh failure rows may include the fixed endpoint label `NODD` or `NCEI`. `RECENTLY_MISSING` means a station/year returned explicit HTTP 404 within the previous hour and was skipped locally, not a new network request. No station identities or URLs enter the report. The physical-device observation path still needs verification.

## Availability and fair history bootstrap

0.4.7 may report `GHCNH_AVAILABILITY_DOWNLOAD` or `GHCNH_AVAILABILITY_PARSE` with the fixed NODD endpoint. Failed/incomplete object lists do not prove absence; annual-file presence does not prove recent measurements. Consecutive exact-run reports may defer already attempted dates for an hour and advance through missing dates, especially ones overlapping retained actual observations. No private prefix, URL, station or coordinate is included.

## WIS2 candidate evidence

The opt-in report separates selected-series counts as `M4 GHCNh observations` and `M4 WIS2 observations`, with a fixed `M4 observation source` label. Counts describe selected usable evidence, not all stations, cached objects or independent samples. `M4 WIS2 issue` currently records aggregate acquisition outcomes only; no raw exception or station identifier. Verify a signed ARM64 APK with a qualified local WIS2 station, two ordinary refreshes and explicit diagnostic refreshes, actual WIS2 observations/matches, unchanged cached forecast during maintenance, historical accumulation, safe equal fallback and offline cache. Existing real usable GHCNh evidence also remains eligible where WIS2 is unavailable. WIS2 precipitation is not admitted until its exact interval and QC semantics are qualified; no threshold relaxation.

## Delivered official run capture

The new optional aggregate `M4 delivered run results` distinguishes first captures inserted, existing identities retained, ineligible source paths (including missing exact run provenance and elapsed valid times), and local archive failure. It refers to the current successful snapshot after publication, not the earlier historical preparation. `M4 stored runs` is the rolling model/provider/run count read during preparation; it is not a monotonic acquisition counter and may not yet include a capture made by that diagnostic refresh. Direct cross-check captures are excluded from the current historical weighting sample pool. No identifiers, timestamps of individual runs, forecast values, coordinates or exception detail are disclosed by these counters.

`M4 individual run results` separately records successful and failed per-family recent non-00Z archive requests. A missing line means no individual request was made in that preparation. These are capture outcomes, not independent samples or proof of earlier publication. Ordinary current publication does not wait for these requests. The existing weight sample counts remain daily-only pending qualification.

The individual result line also includes `inserted` (new immutable archive identities committed by the store), not merely successful transport responses. The general attempted flag is true when either legacy daily or individual acquisition is attempted; a stable rolling count alone cannot demonstrate failure or success. Preserve separate delivered insertion evidence and existing historical sample counts.

`M4 publication hints` is a bounded count of model families with eligible recent public publication metadata (zero to three), not an archive success counter. Hints contain no coordinates and do not enter forecast provenance or weights. A metadata hint can trigger an earlier 00Z archive request; strict validation and actual insertion remain separate.
