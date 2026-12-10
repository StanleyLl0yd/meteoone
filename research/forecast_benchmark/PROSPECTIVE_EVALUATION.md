# Prospective paired forecast evaluation — public-grid pilot

This research-only tool scores the fixed pilot predeclared in the #303 checkpoint, not a production weight policy. It compares the actual delivered forecast, unchanged equal-family baseline and three individually collapsed model families captured by the same production Kotlin fusion engine. It does not recreate fusion in Python or modify the Android app.

Use the original capture JSON, original manifest, checkpointed SHA-256, exact probe SHA and the GitHub Actions artifact creation timestamp and ID. Never substitute a later capture or choose a station after seeing scores. Use forecast valid times strictly after the artifact freeze, even if the device's issue timestamp was earlier. Leads are relative to the completed device issue time, not an inferred common model run. The whole observation interval must start at or after freeze. Surface truth is the nearest usable observation strictly after freeze, at most 30 minutes away, with earlier tie-break. All variants must have data on the identical observation/forecast key for common metrics. Report individual availability even when no five-way common sample exists.

Only production-normalized GHCNh truth from the fixed public station for each grid is eligible. Preserve raw catalog and station/year payloads and their hashes; record the source and normalization SHA and hash of the normalized TSV. The TSV columns are specified in `prospective.TRUTH_COLUMNS`; each surface record has an empty interval start and no precipitation value; each explicit precipitation record has an interval and amount with surface fields empty. Missing values are empty, not zero. Reject duplicate canonical timestamps and intervals and station substitution. The test-only bridge below uses the unchanged production parser, station-distance ranking, QC normalization and explicit accumulation model. Do not score before the future window ends and actual eligible observations arrive. No private device location or owner observations.

First collect the fixed public data into a new directory, only after the declared future window ends:

```sh
python3 -m research.forecast_benchmark.prospective_truth \
  --capture prospective-capture.json --manifest prospective-manifest.json \
  --capture-sha256 CAPTURE_SHA256 --probe-sha PROBE_SHA \
  --artifact-created-at ARTIFACT_CREATED_AT_UTC --out-dir pilot-truth
METEOONE_PROSPECTIVE_TRUTH_DIR="$PWD/pilot-truth" ./gradlew \
  :verification:data:test --tests '*GhcnhProspectivePilotTest.normalizePinnedPublicEvidence'
```

This opt-in test-only bridge runs the production GHCNh parser and normalizer on the exact downloaded bytes, validates station identity and the 75 km spatial bound, and records the latest raw timestamp even beyond the retained window. Preserve source-manifest.json, windows.tsv, the raw payloads, coverage.tsv and truth.tsv together with their hashes. The 2026 pilot requires complete successful bounded downloads from the fixed HTTPS bucket; any unavailable input is an explicit collection failure, never a station substitution. A fresh acquisition directory is required. Check `coverage.tsv` before exposing scores: if the latest raw timestamp has not reached the verification window, report incomplete source publication and collect again later without reading results or tuning. After adequate publication maturity, record remaining missingness rather than requiring full coverage or excluding unfavorable strata. Retain the first scored dataset, not a repeatedly selected version.

Run the paired scorer from repository root with the exact checkpointed values:

```sh
python3 -m research.forecast_benchmark.prospective \
  --capture prospective-capture.json --manifest prospective-manifest.json \
  --capture-sha256 CAPTURE_SHA256 --probe-sha PROBE_SHA \
  --artifact-id ARTIFACT_ID --artifact-created-at ARTIFACT_CREATED_AT_UTC \
  --truth pilot-truth/truth.tsv --truth-sha256 NORMALIZED_TRUTH_SHA256 \
  --evaluation-sha EVALUATOR_SHA --out paired-result.json
```

The scorer verifies the raw source manifest, exact window plan, all raw payload hashes, fixed station distance, normalized row counts and raw archive progress beyond the verification window before producing metrics. It fails closed if publication is immature or input provenance differs. It refuses to overwrite results. It emits per-grid/lead/parameter/interval-duration possible, observed, variant prediction-available, variant matched-available and common paired counts; MAE/RMSE/bias or mean wind-vector error and component bias. Explicit exact precipitation intervals and research-only complete contiguous hour sums are distinct strata. Generic precipitation has no documented duration and is never admitted. No extrapolation, interpolation, partial sums, trace-as-zero, cross-duration weight transfer or claim that multiple hours are statistically independent.

## Frozen pilot identity

[Capture run 48507915150](https://github.com/StanleyLl0yd/meteoone/actions/runs/48507915150) completed successfully on native API 33 ARM64. The predeclared protocol was committed before capture at `b7053f125483dd0cb29448c86fb91a9058571654`; its unchanged copy is `PROSPECTIVE_PILOT_20261210.md`. The original artifact is [16384424840](https://github.com/StanleyLl0yd/meteoone/actions/runs/48507915150/artifacts/16384424840), created 2026-12-10T08:53:58Z, expires 2027-01-09T08:53:57Z. Archive SHA-256 `87cf0d33392c2afd8728e91b693b206c1c0dcc4b95548a18c4195b5a43c25875`; inner capture SHA-256 `9b02830eb50f3250b18747420b157707662065fdd9aefb8d8fa6ffc3a57de115`. Both 72-point horizons extend from 2026-12-10T09:00:00Z to 2026-12-13T08:00:00Z. All six forecast sources succeeded at both grids; delivered and equal forecast fields are identical in both captured records. This is a fallback/collection result, not a skill result. For source publication maturity, the raw series must progress through 2026-12-13T08:30:01Z.

One issue at each of two selected public grids is a pipeline pilot, not a generalization test or adequate independent sample for significance. Missing and sparse outcomes are reported honestly. Do not tune the production weights on this pilot. Any follow-on independent evaluation must be predeclared with fresh evidence.
