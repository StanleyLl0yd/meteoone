# Local hourly temperature replay · temp-v1

Research only, descriptive. No adapter to a private database, device collector,
scheduled task, runtime dependency, release condition or change to M6/M8.
The unit is one published air temperature in °C, before display rounding.

From the repository root:

```sh
python3 -m unittest research.forecast_benchmark.tests.test_local_temperature
python3 -m research.forecast_benchmark.local_temperature.report
python3 -m unittest discover -s research/forecast_benchmark/tests -v
```

## Evidence map at 946ca5d8

| Fact | Production evidence and when known | Boundary for replay |
|---|---|---|
| Input | [M1](../../../forecast/data/src/main/kotlin/com/sl/meteoone/forecast/data/execution/M1ForecastEngine.kt) accepts paths. ForecastSnapshotMapper stores provider, family, optional modelRun and source hours at publication. | Model initialization differs from acquisition and generation. No durable per-path first receipt clock identified. Require receipt at or before issue. |
| Target | [VerificationModels](../../../verification/domain/src/main/kotlin/com/sl/meteoone/verification/domain/VerificationModels.kt) uses valid minus run, local valid month and reduced grid. | Hours [0,6], (6,24], (24,48], (48,72]. No lead inferred from a proxy retrieval. Timezone and station are fixed per profile. |
| Fusion | [ForecastFusionEngine](../../../forecast/domain/src/main/kotlin/com/sl/meteoone/forecast/domain/ForecastFusionEngine.kt) groups paths by family. [Weight adapter](../../../forecast/verification-weighting/src/main/kotlin/com/sl/meteoone/forecast/verification/VerificationForecastModelWeightProvider.kt) can refuse measured weighting. | E averages within-family medians in arrival-list order of first family occurrence. Known families only. F is supplied unchanged. No second weight policy or re-estimated F. Per-hour weight decisions and algorithm revisions are not proven by a diagnostic counter. |
| Publication | [Repository](../../../forecast/repository/src/main/kotlin/com/sl/meteoone/forecast/repository/DefaultForecastRepository.kt) publishes preliminary and final snapshots. [Room v5](../../../core/database/src/main/kotlin/com/sl/meteoone/core/database/MeteoOneDatabase.kt) adds publication sequence, timestamp and stage. [Store](../../../core/database/src/main/kotlin/com/sl/meteoone/core/database/ForecastSnapshotStore.kt) reads issued history with 180-day pruning and latest exception. | [UI](../../../app/src/main/kotlin/com/sl/meteoone/CurrentConditionsSelection.kt) selects an hour. Publication does not prove a rendered frame or actual user exposure. Legacy cache, exact-run archive, diagnostic and automatic acquisitions are not delivered labels. Require explicit issue generation and sequence. |
| Truth | [Matcher](../../../verification/domain/src/main/kotlin/com/sl/meteoone/verification/domain/VerificationMatching.kt) normally allows 30 minutes and prefers earlier ties. [Observation DAO](../../../core/database/src/main/kotlin/com/sl/meteoone/core/database/VerificationObservationDao.kt) merges compatible fields. | Require upstream spatial eligibility, station and QC, exact UTC hour (stricter), °C, immutable first availability and original version. No proven first-seen or revision log in Room. No imputed times. No wind, pressure or precipitation substitution. |
| Pair | [Sample producer](../../../core/database/src/main/kotlin/com/sl/meteoone/core/database/VerificationSampleProducer.kt) checks lead provenance. | One site/station/valid time per dataset for learning. Score first revision of each phase per generation separately. Distinct runs may target the same hour. Report missing slots, reasons, pairs, runs and time blocks. |

Example anchored by existing Kotlin tests
[directAndFallbackDeliveryOfGfsStillCountsAsOneSignal](../../../forecast/domain/src/test/kotlin/com/sl/meteoone/forecast/domain/ForecastFusionEngineTest.kt)
and [measuredTemperatureUsesOnlyExactRunPathsInsideWeightedFamily](../../../forecast/domain/src/test/kotlin/com/sl/meteoone/forecast/domain/ForecastWeightedFusionTest.kt).
At one hour, official GFS 8 and proxy GFS 12 give one family median 10.
ICON 20 gives E = 15. With the verified 1.5:1 weights only exact GFS 8
enters that family's weighted term, F = 12.8. The Python check uses those
goldens, not a byte-equivalent port of the full engine. Separate sign test:
F = 3, Y = 1 gives residual −2, the negative of production signed error.
Only later forecasts may use it.

## Chronology and candidates

Trusted adapters must supply the actual unrounded F, aligned admitted paths,
version labels, and the original decision (measured or equal). Never infer
measured status from a difference between E and F. A public reconstruction
must be labelled as such. A missing input, changed station or context cannot
borrow a profile. Malformed input or conflicting identities abort research.
Corrections are refused on incomplete families, missing exact ancestry,
mixed runs, other decisions, stale, sparse or sign-unstable history. F is
returned directly on refusal. One canonical final target can train, only
after first verified availability. Later revisions never update that label.
Simultaneous issues precede truths. Resume from a sealed event-time boundary
by replaying the versioned, checksummed journal. Checksum detects accidental
corruption, not hostile input. State identity hashes ordered eligible training
rows and profile before each decision. No device persistence.

B shrinks mean residual with 32 zero pseudo-observations. L uses online ridge
updates on intercept, bounded F and family range, and lead/72. N trains only
the readout of eight fixed tanh units. Python Random seed 2317, step .04,
penalty .05, one pass in availability order per refit. Input residual and
correction clipped to ±2 °C. These are engineering stress settings, not
estimated meteorological thresholds. The synthetic −2 test exercises the
bound. At the 120-row floor B retains 79% of a constant signal. Require 14
runs and 40 samples per chronological run half with consistent residual sign
within 30 days. This additional local guard never authorizes M4 weighting.
No regional pooling. Training is intentionally rebuilt for transparent
offline validation. B needs a sum and count, L four fitted scalars, N nine
fitted plus 32 fixed scalars, excluding replay events and interpreter cost.

Synthetic generator starts 2024-01-01 UTC with four issues/day, four leads,
one artificial grid, deliberately biased truth, missing labels and two stages.
The mock F corresponds to weights 1.5:1:1, the preview uses equal fallback.
First 11 days warm up, next 10 select B or L and last 21 demonstrate scoring.
Require issue and valid time within a partition, available truth before its end.
No score here describes a phone. Compare all pairs, common support and applied
subset. Bias = forecast minus truth. Negative paired MAE delta favors candidate.
Report counts per phase, site, season, lead and family set, path changes,
refusals, late labels and fraction worse. 48-hour UTC run blocks resampled
synchronously 1,000 times, seed 2317, percentile 95% interval with at least
eight blocks. Blocks can still be dependent. No hourly independence claim.

## Prospective descriptive protocol, frozen before new outcomes

Question: does B reduce final hourly MAE versus F on the same targets? Compare
L and N against F and the lower validation MAE of B/L (ties favor B). Require
common support for model ranking. No effect size, acceptable degradation or
power estimate is justified by artificial data. No deployment, even for an
apparently favorable interval. Keep F. Record null, adverse and missing results.

Separate public reconstruction only. Berlin public grid, Europe/Berlin,
GHCNh GMI0000EDDI subject to fresh catalogue and production eligibility.
Original GFS/IFS/ICON 00 UTC runs, first publication in [09,10) UTC, targets
12 through 23 UTC, bucket (6,24]. Daily unique release key is the run's Unix
second as a string. Eligible partial forecasts remain in coverage. Report other
buckets on development data separately. Warm up 2027-02-01 to March 1, validate
March 1 to April 1, evaluate April 1 to May 27 (exclusive), 56 planned runs
and 672 final targets. Truth deadline June 10 00 UTC. No overlap of target
dates. Rolling updates use only earlier available labels. No substitution,
backfill, test tuning or reuse of frozen M6 artifacts. Record absences as
unavailable, never assign zero error. Use trial.evaluate(events, as_of) with
audited records only. It checks eligibility and maturity, not source authenticity.
No collection activated. No preverified public issue/availability stream yet.
Before starting, freeze an independent manifest of code, catalogue, provenance,
unit/QC and clock evidence. If unavailable, record missing slots and predeclare
another period before new data. Never claim these are actual user deliveries.

Development budget: standard library only, zero added requests, no additional
retention or permissions, replay under 60 CPU seconds and synthetic journal under
5 MiB for this fixture. Before any separately authorized Android trial, compare
matched cold/warm runs on physical ARM64, cache/first/final p50 and p95,
CPU, peak memory, storage, APK/AAB size, traffic, battery, cancellation,
restart, DST and rollback. Require unchanged fallback and no additional wakeups.

### Reproducible development results

Run the report normally and again with `--reverse` to invert the residual
at the synthetic test boundary. This additional stress case was explored
after the first demo. It has no role in the independent period or selection.
On the unchanged generator 314 of 335 in-window final targets match (79 runs,
21 days, 11 two-day blocks). The final hour exactly at the exclusive end is
outside the partition. L won validation over B. Values below are MAE in °C.

| Synthetic case | F | B | L | N | Refused / issued |
|---|---:|---:|---:|---:|---:|
| Original | .402 | .320 | .312 | .316 | 0/335 |
| Reversed | .402 | .474 | .380 | .363 | 195/335 |

B degrades after reversal. On the original sequence the paired N minus L
delta is +.004 °C (descriptive interval −.005 to +.010). The stress case
changes the ordering. Neither is an independent forecast comparison.
