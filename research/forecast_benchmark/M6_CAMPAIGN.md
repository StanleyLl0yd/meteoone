# M6 independent public-grid campaign

The consumed 2026-12-10 pilot remains unchanged. This harness is research-only, with no change to forecast selection, quality control, Android permissions or runtime resources.

The design in [#364](https://github.com/StanleyLl0yd/meteoone/issues/364#issuecomment-7890128780) fixes the four public grids/stations and six consecutive daily issue slots (09 UTC, accepted capture window 08–12 UTC). The issue anchor, exact protected production SHA and GHCNh catalogue SHA-256 must be frozen before the first slot; they are intentionally not selected here. The catalogue and station distance must be verified before capture. A missing slot or grid final forecast is missing evidence, not a reason to replace the date or station. No scoring is allowed until real truth is available after the frozen valid window.

## Capture reader

`campaign.py` reuses the pilot's unchanged point validation and evaluation data model. It validates:

- The predeclared plan (`schema: 1`, `kind: m6_public_grid_campaign`, `anchor_date`, `production_sha`, `catalog_sha256`, exact `grids`, `slot_count: 6`, `issue_utc_hour: 9`, `window_utc_hours: [8,12]`). The caller must pass the independently verified plan digest and GitHub approval time, not a time asserted by the plan itself.
- A capture (`schema: 1`, `capture_kind: prospective_public_grid_campaign`, `slot_date`, all four ordered public grid records). Each grid record binds the fixed grid/station, refresh outcome and all observed immutable publications. Each publication carries `publication_sequence`, `preliminary`, `published_at`, `generated_at`, the delivered/equal/individual-family variants, accepted input forecasts and failed source identities. Variant and input points use the original pilot field names.
- The original unscored manifest binds exact slot, production/probe SHA, plan/catalogue SHA-256, capture size and SHA-256. The caller must independently verify artifact creation time and the checkpointed capture/probe identity; scoring includes only times after artifact freeze.
- A successful refresh must provide exactly one final publication after any observed preliminary revisions. An unsuccessful refresh has no final publication, but any actual preliminary publications remain distinct. All comparisons retain missing variants. Preliminary revisions must never be treated as additional independent issues in aggregate results.

## Remaining before capture

1. Reuse the frozen native ARM64 pilot instrumentation and pinned isolated workflow, updated to collect ordinary refresh publications and match the actual final receipt sequence on the reviewed M6 production SHA. Derive equal and family-only variants from each publication's own accepted inputs with the production equal-family fusion engine. Record actual observed preliminary revisions, not reconstructed predictions.
2. Verify the exact fixed catalogue snapshot and station availability/spatial eligibility without changing stations according to scores. Validate the capture and manifest workflow with synthetic data or an isolated non-campaign dry run. Commit an anchor only after harness verification, before any campaign capture.
3. Freeze each slot's original artifacts and digests before its scored valid times; never backfill a missed slot. Wait for actual GHCNh archive maturity, invoke production normalization, retain precipitation interval semantics and report paired final results per slot/grid/lead. Report preliminary publications separately. Use blocked descriptive differences; do not claim independent hourly samples, tune weights on the campaign, or hide missing observations.

No campaign data or score is produced by these validator tests.
