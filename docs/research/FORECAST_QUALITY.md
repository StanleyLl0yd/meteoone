# Forecast quality and product maturity

Status: approved development direction; implementation and evaluation results must be recorded separately. See [ROADMAP](../../ROADMAP.md) for sequencing and [M4 verification](../architecture/VERIFICATION_ENGINE.md) for the unchanged production safety contract.

## Objective

Provide the most useful, reliable local forecast possible within smartphone resource limits. A multi-model forecast is not inherently more accurate. Demonstrate where fusion helps, where it is neutral or worse, and where evidence is insufficient. Do not promise universal superiority.

## Evaluation protocol

- Reuse the M0 research harness and existing immutable forecasts, provenance and public observations where suitable. M0 is historical development evidence, not an independent holdout for changes informed by it.
- Predefine evaluation windows, geography, parameters, lead buckets, baseline definitions, coverage requirements and materiality/uncertainty criteria before examining the evaluation outcomes. Use chronological development/validation separation and a later untouched test window or rolling-origin evaluation with strictly past-only learning. Never use observations unavailable at forecast issue time for weights or model selection. Do not tune on a consumed holdout; reserve new evidence for a new claim.
- Compare the actual delivered fusion, the unchanged equal-family fusion, and each eligible ECMWF IFS, DWD ICON and NOAA GFS family; include additional eligible families only with trustworthy provenance. Compare identical targets, valid times, lead buckets, parameters, observation QC and compatible accumulation intervals. Do not count duplicate provider paths as extra models. Keep direct official cross-checks distinct from normalized full-horizon delivery.
- Report paired sample/run counts, observation availability, forecast coverage, missingness and partial failures alongside MAE, RMSE and bias for scalars, vector error for wind and exact-interval precipitation error. Use appropriate run/time/location-blocked uncertainty estimates when sufficient data exists; do not treat correlated hourly errors as independent. Report stratified results by location/region, season, lead and parameter, and clearly label sparse strata. Precipitation event metrics may supplement valid exact-interval evidence, not replace it.
- Evaluate improvements against both the equal baseline and individual families, including regressions and coverage changes. Document reproducible code/data identifiers, source SHA, collection/evaluation dates and results, including negative findings. Claim only demonstrated improvements; otherwise retain the safe baseline or restrict the improvement to the validated scope.
- Do not relax M4 evidence thresholds, QC, matching, geographic constraints, retention or provenance to manufacture positive scores. Unequal weights are optional and guarded; fallback is correct when evidence is inadequate. No calibrated numeric confidence without independent probabilistic calibration.

## Device and source reliability

First complete physical acceptance in [#303](https://github.com/StanleyLl0yd/meteoone/issues/303). Differentiate missing archives, transport failure, stale or QC-ineligible observations, interval mismatch, and insufficient matched evidence. Use the existing opt-in sanitized diagnostics. Public-grid experiments are valuable but do not replace physical-device evidence. Consider eligible supplementary public observation sources (including fresh WIS2 only over authenticated HTTPS) if a measured regional or precipitation gap persists; do not fabricate observations or add a server.

During M6, record representative physical-device/API and network scenarios: cold and warm refresh, intermittent connectivity, partial source outage, offline launch and repeated foreground use. Measure total and stage latency, bytes transferred, peak memory, storage growth and energy/battery impact; document test conditions, practical budgets and acceptance outcomes before optimizing. Prefer cached display, bounded incremental acquisition and cancellation. Avoid unnecessary downloads and retries; keep current forecast usable when history/verification fails. Preserve Android-only architecture, coarse-location privacy and existing transport and native safety bounds.

## Delivery discipline

Keep 1.0 scope focused on a clear 72-hour forecast, trustworthy provenance, comparison, offline availability and RU/EN usability. Complete M6 and M7 after the mandatory acceptance and release gates; an honest comparison with no universal accuracy win is acceptable, unsupported claims are not. Defer radar, alerts, widgets, saved locations and a longer horizon to M8. No speculative ML, backend, architecture rewrite or new dependency without demonstrated need. Maintain the active GitHub checkpoint and reuse completed evidence. Follow protected integration and signed APK/AAB publication policy; store upload remains manual and requires exact stable APK acceptance.
