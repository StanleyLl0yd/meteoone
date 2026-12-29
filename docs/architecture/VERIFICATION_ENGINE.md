# Verification Engine

Status: **M4 COMPLETE**. Production refresh composes local verification evidence; unequal model-family weights remain guarded by the evidence, provenance, recency, materiality, and stability gates below, with deterministic equal-weight fallback.

MeteoOne M4 measures forecast skill before it changes production fusion weights. The verification path is deliberately separate from provider transport and from the latest offline forecast cache.

## Data flow

```text
historical SourceForecast evidence
        +
surface observations
        ↓
canonical verification matching
        ↓
per-sample errors
        ↓
skill/bias aggregates
(location/region × season × parameter × lead)
        ↓
guarded model-family weights
        ↓
Forecast Fusion Engine
```

The fusion engine must keep the existing equal-weight behavior whenever the verification layer cannot provide sufficient, stable evidence.

## Domain boundary

`:verification:domain` is a pure JVM module. It depends only on MeteoOne-owned `:core:model` types and owns:

- verification parameters;
- the 0–6 h, 6–24 h, 24–48 h and 48–72 h lead buckets established by M0;
- meteorological seasons;
- canonical public observation-station metadata;
- canonical surface and precipitation observations;
- verification sample identity/provenance;
- scalar and wind-vector error primitives;
- exact-interval precipitation comparison.

It does not depend on Android, Room, HTTP, WIS2/GHCNh formats or provider DTOs.

`:verification:data` is the pure JVM transport/normalization boundary for M4 evidence sources. It owns bounded NOAA/NCEI GHCNh station discovery plus station/year PSV retrieval, format validation, source/QC preservation, candidate fallback and normalization into MeteoOne-owned observation types.

## Identity and privacy

Every verification context retains both provider pipeline and model-family identity. Provider paths may be diagnosed independently, but multiple providers carrying one model family must never multiply that model family's fusion weight.

Verification persistence uses only the existing privacy-reduced `ForecastCoordinate`. Exact device coordinates remain transient and must never be written into verification history.

Public observing-station coordinates are not user-location data, but station selection must still be performed against the privacy-reduced forecast coordinate in production M4.

## Observation transport

The M0 Roshydromet adapter is a research exception that uses a measured HTTP-only endpoint. Production Android M4 must not reuse that transport.

Production observation ingestion uses HTTPS and real station measurements only. NOAA/NCEI GHCNh remains the historical/reserve source because station/year archives support catch-up after the app has been offline. WMO WIS2 core SYNOP is the preferred fresh path where qualified station coverage exists. Global Cache retention is too short to replace the historical archive. Transport/parsing stays outside the verification domain.

GHCNh station/year requests are bound to one of two exact NOAA distribution HTTPS hosts (NODD S3 or NCEI), unescaped path, station id and year and inherit the common bounded-response/no-redirect transport. Provider station IDs are preserved byte-for-byte; the 11-character grammar permits the observed ASCII letters/digits, hyphen and underscore in the eight-character suffix, with an uppercase-alphanumeric three-character prefix. No path separators, dot segments, percent escapes, query or fragment are accepted.

The current 88-character fixed-width station catalog ends in a two-letter country code, not an ICAO value. Known unusable optional WMO tokens and impossible elevation placeholders become missing only in that layout; the legacy ICAO layout remains validated. Two observed country-XX rows with out-of-range latitudes and swap-shaped coordinate pairs are excluded from ranking, not corrected by guessing. Identity/duplicate validation includes excluded rows. Other malformed input remains fail-closed.

Catalog download is limited to 8 MiB. Ordinary annual PSV requests are limited to 32 MiB. Only a response-too-large result enables bounded exact 4 MiB ranges (at most 16 calls/64 MiB total per annual file), with stable strong ETag, If-Match, identity encoding and exact Content-Range validation. The range loop checks a 45-second elapsed guard around each call/chunk; an individual transport call retains its own timeout. The parser bounds physical lines to 100,001, data rows to 100,000, individual range lines to 64 KiB, and retained rows to 32,768 per year. All downloaded rows are validated; only the requested window is retained. Production M4 uses a 30-day observation window.

PSV parsing is driven by normalized header names rather than column positions. Current GHCNh v1.1 data identify rows with `Station_ID`, an ISO UTC date-time and named latitude/longitude/elevation fields; the parser also accepts the NCEI search aliases `STATION` and `DATE` without changing identity semantics.

For every retained weather value the data layer preserves the five GHCNh attributes: measurement code, quality code, report type, source code and source station id. Canonical M4 observations accept only values with no failure flag or the legacy documented pass-all-QC codes `1`/`5`; suspect/error flags remain raw evidence but do not become verification truth. Duplicate timestamps are resolved by usable-field completeness, while equal-quality/equal-completeness conflicts become missing instead of being guessed.

Generic `precipitation` remains raw evidence because its accumulation interval is not intrinsically fixed. Canonical precipitation is emitted only from explicit-duration GHCNh fields (5/15 minutes and 3/6/9/12/15/18/21/24 hours). Trace reports are preserved as source evidence but are not fabricated as 0 mm.

## Matching semantics

M4 normalizes observation input order and matches each instantaneous forecast parameter to the nearest observation that actually contains usable evidence for that parameter, within 30 minutes. An observation with a missing field does not hide another valid observation within the tolerance. The 30-minute bound is a hard production maximum inherited from the M0 scorer; callers may narrow it but cannot broaden it. Equal-distance ties choose the earlier observation deterministically.

Matching is parameter-by-parameter. Missing forecast or observed values produce no sample. Calm wind remains the zero vector and does not require a direction; non-calm wind without direction remains unusable rather than receiving a fabricated bearing.

Precipitation does not use nearest-time matching. A sample is emitted only when one forecast precipitation interval exactly equals one observed interval. M4 does not sum partial forecast intervals, interpolate observations or manufacture hourly precipitation truth.

Every emitted sample retains the privacy-safe forecast coordinate, provider delivery path, model family, exact model run, valid time, lead bucket, local meteorological season, observation station and observation timestamp/interval. Re-running the matcher over identical retained evidence therefore produces the same ordered sample set.

## Metric semantics

Temperature and sea-level pressure use signed error, absolute error and squared error.

Wind uses meteorological vector components. Calm wind is the zero vector and does not require a fabricated direction. Non-calm wind without direction is not a usable vector sample.

Precipitation is compared only when forecast and observation intervals are exactly compatible. Partial coverage, interpolation and synthetic hourly truth are forbidden.

Missing values produce no sample. They are never replaced by zero.

## Skill aggregation

Per-sample evidence is aggregated twice: at the exact privacy-reduced 0.1° forecast coordinate and at a deterministic 5°×5° coarse grid. The coarse grid uses no administrative or national boundaries; latitude bands are anchored at -90° and longitude bands at -180°, with the north-pole value assigned to the final 85°..90° band.

Provider-path samples remain available as diagnostics, but model-family skill collapses duplicate delivery paths for the same model-family/run/valid-time/observation identity into one independent sample. Scalar duplicate paths use the median signed error. Wind duplicate paths use component-wise median vector error. This mirrors the M0 rule that multiple deliveries of one model family do not create additional model votes.

Each skill cell is keyed by scope, meteorological season, parameter, canonical lead bucket and model family. It carries independent sample count, distinct model-run count, distinct coordinate count, valid-time coverage and observation-time coverage so the later weight policy can enforce explicit sample and staleness gates. Temperature, pressure and compatible precipitation retain bias/MAE/RMSE; wind retains mean u/v component error and mean vector-error magnitude. Provider diagnostics carry the same coverage and metric family but never increase the model-family independent sample count.

## Weight safety

M4 does not convert one small campaign or one pooled winner directly into production weights. The guarded policy remains parameter- and lead-specific and tries evidence in this order:

1. exact privacy-reduced coordinate + meteorological season;
2. the containing 5°×5° region + meteorological season;
3. equal model-family weights.

The default activation floors are deliberately conservative safety gates rather than claims of statistical optimality: at least 120 independent samples and 14 distinct model runs per model family; regional evidence also requires at least three distinct privacy-reduced coordinates. Evidence older than 30 days is stale. For temporal stability, the ordered run set is split into chronological halves and each half must retain at least 40 samples and five runs per model family.

Unequal weights require the same unique model-family winner in the full window and both chronological halves, with at least a 5% skill advantage over the runner-up in every comparison. Temperature, pressure and precipitation use MAE; wind uses mean vector-error magnitude. Missing, sparse, stale, geographically narrow, immaterial or unstable evidence returns equal weights.

When all gates pass, weights are derived monotonically from measured skill and normalized to mean 1.0. The strongest-to-weakest ratio is capped at 1.5×, so short-term evidence cannot suppress a model. These bounds are safety policy, not calibrated probability or numeric confidence. Every measured decision exposes its scope, full/half scores, sample/run counts, latest observation time, winning model family, material margin and ratio bound.

Provider delivery paths never receive independent weights. #190 collapses duplicate paths inside one model-family/run/valid-time/observation identity before the policy sees independent skill; provider-path metrics remain diagnostic only.

Until every applicable gate passes, the evidence-backed result remains the existing M0 equal model-family weighting.
## Fusion integration

The forecast domain owns a small verification-agnostic model-family weight-provider boundary. `:forecast:domain` does not depend on Room, observation transport or verification storage. `:forecast:data` adapts the guarded M4 policy to that boundary by mapping only the four verified parameters (temperature, sea-level pressure, wind and precipitation) plus exact model-run-derived lead, local meteorological season and the privacy-reduced forecast coordinate.

Provider paths still collapse before model-family weighting. The equal baseline is unchanged and may therefore use all valid delivery paths for that model family. The measured candidate is stricter: only provider paths that expose one common exact non-null model run may contribute its weighted value. A null-run Open-Meteo delivery is never assigned the run exposed by a direct official path and is never folded into that exact-run measured value.

At least two model families must expose measured candidates for the same exact run before the policy is queried. Families without trustworthy exact-run provenance remain present in the final fusion with their legacy collapsed value and neutral weight 1.0; they are not included in the measured-policy request. UNKNOWN model families are likewise never dynamically weighted. Conflicting exact runs cause equal fallback rather than run selection or inference.

The integration is fail-safe. `EqualFallback`, missing or conflicting run provenance, unsupported parameters, malformed/mismatched measured weights, or an evidence-provider failure all execute the existing equal-weight fusion path. When weights are equal, scalar averaging and circular wind-direction behavior are not replaced by a numerically different implementation.

Temperature and sea-level pressure use guarded weighted model-family scalars. Precipitation first runs the existing exact interval-selection rule and only then weights values from the selected interval. Wind uses measured model-family weights on meteorological vectors; if complete vectors or trustworthy run provenance are unavailable it retains the established equal speed/direction behavior. Wind gusts and all other fields remain equal-weight because M4 has no verified skill metric for them.

`:forecast:data` exposes an explicit Android composition overload that accepts already-collected `VerificationWeightSampleSource` evidence. Fusion itself performs no observation/history I/O; acquisition, persistence and matching stay in their existing M4 capabilities. The ordinary `M1ForecastEngine.android(context)` factory remains the equal-weight path when no evidence source is supplied, while the Android repository composes the M4 evidence lifecycle around the production refresh delegate.

## Production evidence lifecycle

`:forecast:repository` is the production I/O composition boundary for M4. Before an ordinary forecast refresh it prepares only bounded local verification evidence, exposes that evidence through a refresh-scoped sample source while the delegate forecast runs, and clears the sample source in `finally` so evidence cannot leak into a later refresh.

The coordinator works on a 30-day verification window and targets 14 complete exact 00Z model runs. A refresh acquires at most two missing eligible exact runs while bootstrapping; once the target is present, it may still acquire the newest missing eligible run as history advances. Exact-run acquisition remains bounded by the existing M4 source and persistence contracts.

Persisted public GHCNh stations are reused and re-ranked against the privacy-reduced forecast coordinate before any station-catalog request. Stored observations are bounded to the current evaluation time, so future-dated rows cannot satisfy freshness. When new exact runs are being acquired, observation evidence older than seven days is refreshed; absent usable stored evidence also triggers bounded acquisition. Room v6 records device availability on first admission of each measurement.

Samples are produced from retained exact-run history plus the selected stored observation series and exist only for the current refresh. Any non-cancellation verification acquisition, storage, matching or policy-preparation failure degrades to empty evidence, which preserves the established equal-weight fusion behavior. Coroutine cancellation is always propagated.

This lifecycle is opportunistic application-driven repository composition only. Since 0.4.10 ordinary foreground refresh reads already committed local evidence without historical network work; a best-effort catch-up follows successful current snapshot publication in the application composition scope. M4 adds no backend, central scheduler, provider-health service, persistent background orchestration or other M5 capability.

Measured weights therefore change only fields and hours for which both current forecast provenance and historical M4 evidence satisfy the full safety contract. Everywhere else fusion is deterministically identical to the M0/M1 equal-weight baseline.

### GHCNh delivery resilience (0.4.6)

NOAA Open Data Dissemination (NODD) publishes the same dataset in the public `noaa-ghcnh-pds` bucket ([registry](https://registry.opendata.aws/noaa-ghcnh/)). Live probe [48381221476](https://github.com/StanleyLl0yd/meteoone/actions/runs/48381221476) verified byte-identical catalog and annual PSV on both distributions, HTTP 206 with a validator, and identical 404s for four public test stations. NODD is tried first; the exact NCEI endpoint is a single alternative for transient IO, HTTP 408 or 5xx (and catalog 404). No redirect, credentials, rate-limit bypass or relaxed TLS trust is introduced. Range failover restarts the entire file on the second host; no cross-host partial representation or validator is reused. Source identity, QC, spatial/temporal bounds and stored schema remain unchanged. Up to 20 locally ranked eligible candidates are considered but only five candidates with uncached requested years are downloaded per refresh. Explicit primary-endpoint year 404s are remembered for one hour in a bounded in-memory cache (256 station-year entries); transient IO, secondary-endpoint 404 after primary IO, and other failures are not remembered as absence. Only the last ranked candidate result is cached in memory for one hour, keyed by privacy-reduced target and elevation. Neither cache is persisted. Equal fallback remains mandatory without adequate evidence.

### Availability-aware bootstrap (0.4.7)

The full GHCNh inventory was 93,429,630 bytes on both official distributions ([probe 48393241440](https://github.com/StanleyLl0yd/meteoone/actions/runs/48393241440)); downloading it for an Android refresh is not justified. [Probe 48393424034](https://github.com/StanleyLl0yd/meteoone/actions/runs/48393424034) confirmed compact annual NODD ListObjectsV2 responses by public three-character station prefix (285 bytes to about 342 KiB per page, including truncated lists). Rank all locally eligible catalog stations under the existing distance/elevation constraints, then prefer known annual objects, unknown coverage, and finally stations absent from complete listings. Only the needed year(s), fixed NODD bucket, validated public three-character prefixes, at most eight requests and 512 KiB per list; stop on first list failure and retain ordinary ranking for unknown coverage. Truncated responses never establish absence; no continuation tokens, credentials, external XML entities or redirects. Annual object existence is a ranking hint, not proof of current observations, and no station is excluded solely by the listing. Existing candidate pool/download bounds remain 20/5. Cached ranked results are keyed by target, elevation and requested years.

The coordinator reads existing bounded observations before planning exact runs. A one-hour in-memory retry cooldown for attempted dates (one normalized coordinate, within the 30-day window) allows newer incomplete dates to stop monopolizing the two-date budget. Prefer due newest daily run and then missing dates whose 72-hour horizon overlaps real stored observations, including when the overall complete-run target has already been reached. Among eligible due historical dates, unattempted dates precede least-recently attempted dates so an hourly refresh cadence cannot repeatedly starve the same older dates. XML is streamed with bounded nesting and external entities disabled. No new sample or weight acceptance threshold, schema or persisted retry state; no fabricated evidence or modification of captured forecasts.

## Forecast quality evaluation and resource efficiency

The [forecast quality protocol](../research/FORECAST_QUALITY.md) governs independent evaluation of the delivered forecast, not a change to the M4 production weight policy. Keep real observation eligibility, immutable run provenance, chronological isolation, existing safety thresholds and equal fallback intact. Measure precipitation coverage separately from skill; missing or incompatible intervals are not zero rainfall. Benchmark foreground refresh and historical preparation costs separately. Any later scheduling or acquisition optimization must preserve bounded transport, cancellation, privacy and offline-first behavior; do not add background location or a proprietary service.

When retrying a partially acquired historical date, do not request a model-family capture again if the immutable archive already contains a complete 72-point Open-Meteo exact capture for that same date, coordinate, elevation and time zone with valid capture chronology, hourly leads and a first lead of 0 or 1 hour. A complete capture is sufficient evidence for that family; do not extend it merely because an alternative 72-hour representation could start one hour later. Partial, mismatched and unaligned captures retain the previous retrieval and immutable archive behavior. Keep the two-date/six-source upper bound, retry scheduling and all matching/weight criteria unchanged. Aggregate diagnostics distinguish network-acquired, failed, downloaded-but-retained and pre-download skipped identities. No new persisted state.

For failed GHCNh candidate attempts that do not end in a fully negative-cached station/year set, retain a bounded process-local retry order (256 station/year-window entries, one-hour age limit, clear on clock rollback). Within the already ranked eligible pool, untried candidates precede previously unsuccessful candidates; previously unsuccessful candidates remain eligible and oldest attempts go first. A successful usable series removes its retry record. The original five-candidate request budget, 404 handling, station distance/elevation constraints, mirror/failover rules, and observation QC are unchanged. This improves exploration after transport or no-usable-data failures without treating transient absence as permanent or persisting coordinates.

### Mixed delivery failure (0.4.9)

Physical v0.4.8 evidence in #303 contains NODD transport IO together with a secondary NCEI 404. A 404 after a primary transport failure is not proof of absence at the primary distribution. Only a year-download 404 from the configured first endpoint establishes the existing bounded one-hour negative cache entry; a secondary 404 remains an explicit diagnostic and the unsuccessful station remains retryable through the existing fair order. This does not add a mirror request after primary 404, increase the per-refresh five-candidate bound, alter station selection, or establish regional availability. Reuse unchanged range validation, QC, matching, immutable captures, and equal fallback.

### Foreground publication and historical catch-up (0.4.10)

Physical v0.4.9 recorded 38,056 ms versus 2,179 ms repository time in successive manual refreshes, with only 61/30 ms after repository return through forecast composition. The prior unconditional await on historical preparation could delay an otherwise ready current forecast; these timings alone do not identify which request stalled. The ordinary path now uses only local stored observations and forecast history captured no later than its evaluation instant, retaining all existing matching and weighting checks. The repository tries the exclusive evidence gate before assigning the forecast issue timestamp and holds it through local evidence selection and current publication. If another maintenance operation already holds the gate, ordinary refresh does not wait and safely uses empty evidence/equal fallback, with an explicit SKIPPED_MAINTENANCE_BUSY manual diagnostic marker. This also prevents a later historical commit from being attributed to an earlier issue. All six current source paths and transactional snapshot publication are unchanged. Only the successful publication triggers an opportunistic history/observation catch-up in the existing application scope; one active operation at most, concurrent requests skipped rather than queued. The worker only acquires/archives evidence; it does not calculate discarded matched samples, modify refresh-scoped samples or replace the current forecast. Full explicit diagnostic refresh serializes with catch-up and still performs the established historical checks. Cancellation is checked between synchronous acquisition stages and before archive writes; existing bounded synchronous calls are not assumed instantly cancellable. No new persisted state, permissions, background scheduler, dependencies or observation/weight thresholds. Record same-manual-operation foreground stages alongside existing snapshot/composition timings. Actual foreground speed, native behavior and owner observation coverage require verification.

### WIS2 fresh observation acquisition (M4 candidate)

Physical 0.4.10 had six successful forecast paths and no usable GHCNh observations. Complete public GHCNh annual object inventory ([49349171464](https://github.com/StanleyLl0yd/meteoone/actions/runs/49349171464)) found 143/2808 locatable Russian catalogue records with a 2026 object; historical catalogue counts are not active-station coverage or evidence of sanctions. WIS2 cache inventory ([49595200085](https://github.com/StanleyLl0yd/meteoone/actions/runs/49595200085)) found 861 Russian, 28 Belarusian and 74 Iranian public station identifiers. OSCAR search timed out in the controlled probe, so the app bundles a compact, digest-pinned 962-row station snapshot derived directly from decoded public SYNOP ([49607098676](https://github.com/StanleyLl0yd/meteoone/actions/runs/49607098676)); the omitted Russian station lacked a usable decoded metadata record. Provenance lives in verification/data/wis2-station-catalog-provenance.json. The snapshot is a release-time bootstrap, not a guarantee of current station availability; refresh it from verified public source evidence as needed. No NOAA or OSCAR metadata request is required for WIS2 selection. National centres for Iraq/DPRK were not observed in the bounded cache discovery; retain GHCNh there and elsewhere without a qualified WIS2 station. No nationality blacklist or change to NOAA GFS.

Use the exact HTTPS WIS2 Global Cache host and reconstruct public station/day object keys. Rank locally on the privacy-reduced coordinate with the existing 75 km/300 m bounds. At most three candidates, two UTC-day lists per candidate (128 KiB/100 objects, incomplete lists rejected), 32 object GETs total (4 KiB each), 45-second elapsed guard between calls, existing bounded synchronous transport timeouts. One station/time revision group contains at most four complete messages; reject partial groups and conflicting values; recognized temporary names are not observations. WIS2 reporting centre and WIGOS identifier are preserved in the existing observation archive. Strict report time and exact catalogue geometry must agree before admission. Use one selected series per parameter, never simultaneous duplicate feeds. Previously archived timestamps are not downloaded again or silently rewritten. No new background scheduler.

The shared ecCodes native API serializes GRIB/SYNOP/configuration. Bundle pins are unchanged except BUFR support and exact generated artifacts; accepted BUFR envelope is one subset, edition 4, master table 0/version 28, local table 0/category 0, descriptors 301150/307080. Exact pinned JNI host regression ([49595081635](https://github.com/StanleyLl0yd/meteoone/actions/runs/49595081635)) matched 36 real BUFR messages and unchanged GRIB representatives. The fixed template carries no explicit per-field QC flags: apply the existing M0 WIS2 physical ranges, missing and conflict checks, no synthetic values. Precipitation remains unadmitted until explicit interval association and QC semantics are verified; no trace-to-zero conversion. Archive definition staging verifies SHA-256 before extraction and retains bounded file/total/path checks. Native ARM64 execution and physical signed APK acceptance remain required.

Ordinary foreground updates still use only local stored evidence. Post-publication maintenance attempts WIS2 independently of GHCNh age or exact-run acquisition, with a one-hour process-local target/elevation cooldown. Fresh eligible WIS2 (latest usable observation within 24h) is preferred; otherwise use GHCNh reserve, or retained WIS2 history if no GHCNh series. Do not mix the feeds or modify M4 sample/weight thresholds; short WIS2 history can legitimately yield equal fallback. All acquisition failures degrade to existing reserve/equal fallback, cancellation propagates. No accuracy or runtime improvement claim without independent matched evidence and device measurements.

## Delivered official run capture

For successful current snapshot publication, archive the first eligible direct NOAA/GFS, ECMWF/IFS and DWD/ICON provider-family-run identity using the already acquired canonical points. Only points strictly later than the actual post-publication capture time and within the existing 72-hour run horizon are eligible; unknown run identity, mismatched source/location or elapsed points are not invented. Record the conservative actual capture timestamp, never append later points to a previously captured direct run, and never replace its values. No additional request or database migration is needed. A local archive failure does not invalidate the current forecast; cancellation propagates. The existing diagnostic reports a separate inserted/retained/ineligible/failed summary after publication. This capture is independent of the historical 00Z schedule.

Direct official paths currently provide sparse cross-check points, not full 72-hour exact-run deliveries. Keep them out of the existing Open-Meteo historical bootstrap completeness and dynamic-weight sample pool until an explicit, independently evaluated multi-cycle qualification accounts for correlated runs and matched targets. Existing historical acquisition, equal fallback and weight thresholds are unchanged in this slice. These captures do not by themselves establish delivered-fusion skill. The expanded collection is qualified independently of the existing daily weighting sample pool.

## Recent individual model cycles

In addition to the established 00Z bootstrap, the historical worker can request individual 06Z/12Z/18Z Single Runs archives, one candidate per family per operation. The newest successfully captured exact direct or archived run for each family/location is the availability hint for that family. A previous expected cycle is only a candidate, not an assertion of availability. The existing Single Runs mapper must successfully validate the actual response; failures are isolated by identity, not treated as missing weather values. A one-hour per-identity cooldown and a 72-hour recent-gap window bound recovery. Previously archived identities are never re-requested or extended. Record actual receipt time for new full-horizon captures. The combined budget stays at most six requests: reserve at most one legacy daily date when any individual cycle is due. No extra current-forecast network request, metadata polling or background service. The ordinary forecast selection's existing publication guard is unchanged; source signals are not a proof of the earliest possible archive publication.

New off-cycle captures are excluded from both legacy 00Z completeness and dynamic-weight samples pending independent day-block/matched-target qualification; a model run every six hours is not four independent days. Existing statistical thresholds and deterministic equal fallback are unchanged. Public source contract: https://open-meteo.com/en/docs/single-runs-api and https://open-meteo.com/en/docs/model-updates .

The first live qualification on the fixed public Berlin grid used the production Kotlin mapper/acquirer on 2026-12-14 06/12/18Z. [Run 49658000162](https://github.com/StanleyLl0yd/meteoone/actions/runs/49658000162) obtained eight full 72-point runs out of nine: all ECMWF and GFS cycles, and DWD 06/18Z. DWD 12Z failed with no source-specific failure classification in that initial probe. Treat it as a failure, not a missing or zero forecast; the per-identity cooldown allows recovery without retrying successful identities. The result is public-grid transport/mapping evidence, not proof of device accumulation, earliest availability or improved skill. Individual diagnostic counters distinguish successfully fetched runs from committed insertions, and the general acquisition flag covers either daily or individual attempts.

## Source-specific publication hints

[Public metadata probe 49721442286](https://github.com/StanleyLl0yd/meteoone/actions/runs/49721442286) verified the documented metadata endpoints and matching 72-point archive response shapes for ECMWF IFS, DWD ICON and NOAA GFS (the two GFS domains agreed). DWD 2026-12-16 00Z was available at run age 4.84h, before the old common guard. [Upstream website mapping](https://github.com/open-meteo/open-meteo-website/blob/7083b2000008b0c1130b7db0281297e3a5f48e7f/src/routes/en/docs/model-updates/+page.svelte) and [forecast alias mapping](https://github.com/open-meteo/open-meteo/blob/18c9926b0f4e6005eac4dee96d0ec90b9dd448d8/Sources/App/Controllers/ForecastapiController.swift) identify the fixed underlying domains: ecmwf_ifs, dwd_icon_global_native, ncep_gfs013 and ncep_gfs025. GFS requires agreement of both metadata runs; ICON native is a hint, not proof of the entire alias. Only recent aligned cycles with actual availability at least 10 minutes before evaluation are eligible. Per-process one-hour cache, at most four parallel metadata GETs of 32 KiB each, fixed HTTPS URLs, no location/query/credentials/retries, no current foreground request. Missing/malformed/stale/inconsistent metadata falls back to existing history hints. The exact archive mapper remains the authority for admission; metadata never labels forecast provenance or bypasses validation. A valid early 00Z hint can capture that family before the seven-hour daily guard, within the same six archive-request budget; the legacy daily path cannot request that early date in the same refresh. Full daily evidence received after evaluation is not used until a subsequent evaluation. Non-00Z captures remain excluded from weight training. The operational direct-source selection guard is unaffected.

DWD 2026-12-14 12Z was rejected twice by the production mapper ([49721044368](https://github.com/StanleyLl0yd/meteoone/actions/runs/49721044368)); the [unit-only probe 49721484230](https://github.com/StanleyLl0yd/meteoone/actions/runs/49721484230) confirmed all five fields were null for all 72 hours and units were undefined. This is absent source data, not a conversion issue. Preserve strict unit validation and bounded retry; no fabricated weather values.

### Availability and supplemental precipitation

Room 5 to 6 adds nullable UTC instants to existing observations, one per
temperature, pressure, wind component and accumulation. The clock marks the
first local archive intake after source validation. It cannot establish the
provider publication time or when a screen rendered. Unknown legacy times
remain null even on duplicate delivery. Enrichment stamps only newly supplied
fields. Conflicts roll back with the transaction. Retention and keys are unchanged.
A future replay must require the relevant timestamps strictly before the
decision, including both components when direction is required. Missing,
invalid or implausible times exclude the measurement from training. No
production learner reads these columns.

When fresh WIS2 supplies surface data but lacks precipitation, mature official
forecast intervals of a supported duration captured by the interval start permit a supplemental GHCNh request during maintenance
or explicit diagnosis. Limit the supplement to one ranked candidate and one
attempt per 24 hours for the current target in a coordinator, skip recent
archived rain, retain the original geography, network bounds and QC. A process
restart resets the attempt throttle. Ordinary foreground preparation reads
local evidence only. Keep the supplemental station and original interval
separate and count observed intervals independently of matched samples.
Explicit 3-hour totals cannot verify a 1-hour forecast. The supported GHCNh
duration list currently has no 1-hour field. Missing or generic precipitation
does not qualify and WIS2 precipitation remains unadmitted.

Report unique exact interval overlaps as coverage only, never as independent
samples or weight inputs. Hourly Open-Meteo data alone cannot trigger an
annual supplemental download. A rain-only archive cannot displace a station
with usable surface data.
