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

The isolated native plumbing probe uses a separate capture kind that the campaign reader rejects, even if it happens to run during an issue window. Its purpose is only to validate ordinary refresh receipt/observation capture and comparison provenance.

`campaign_truth.py` validates the original raw payload identities, exact fixed catalogue snapshot, normalized production observation data and actual source maturity for every grid with a publication. It derives one union window per grid per slot and handles annual files across UTC year boundaries. Only after a mature truth bundle is verified does it score each final and any observed preliminary revisions separately; unavailable grids remain explicit. It does not declare statistical independence, pool revisions, or implement an outcome-based station replacement. The production normalization/download workflow, finite maturity/missingness policy and independent issue/time-blocked aggregation still need to be finalized before the real campaign begins.

## Truth acquisition and finite maturity policy

Before approval, download a single bounded catalogue via
`python -m research.forecast_benchmark.campaign_download catalog --out ghcnh-station-list.txt`.
Preserve its digest and bytes; run the production catalogue parser/ranker against all four
fixed stations using `METEOONE_CAMPAIGN_CATALOG_DIR` and
`:verification:data:test --tests '*GhcnhCampaignTruthTest.verifyFixedCatalog'`.
Do not substitute another station if this fails.

For each original frozen slot, the `campaign_download truth` command validates the
independently supplied plan/capture identities, reuses the exact catalogue snapshot
and downloads only the annual station files needed for actual publications.
No redirects, no unbounded downloads and no overwrite of an earlier attempt.
After all truth windows end, allow a finite 14-day grace period for archive maturity.
Use no more than one new attempt per UTC day; preserve failure/maturity evidence and
stop after the first mature bundle, or at the deadline, whichever comes first.
At the deadline, record a missing/unmatured slot (including the last known reason)
instead of substituting dates, stations or fabricated zero precipitation.
No acquisition or collection after the deadline is eligible for scoring.
Previously frozen mature bundles can still be evaluated after the deadline.

Run the test-only production normalization bridge with `METEOONE_CAMPAIGN_TRUTH_DIR`
and `:verification:data:test --tests '*GhcnhCampaignTruthTest.normalizePinnedPublicEvidence'`.
It reads the pinned catalogue and annual files (including across UTC year boundaries),
preserves original production QC and exact accumulation intervals, and exports normalized
truth and actual latest raw timestamps. A manifest alone does not demonstrate maturity.
A malformed, partially downloaded or immature bundle is not eligible for scoring.

Catalogue qualification on 2026-12-22 found all four fixed stations within 4 km.
The availability probe found that Chicago's selected annual archive had not progressed
since 2026-01-14; the other three reached 2026-12-19. Keep the fixed stations:
a stale archive is evidence of missingness, not a licence to substitute a station.

Before the maturity deadline, scoring still requires all published grids to be mature.
If the deadline expires, only a complete verified bundle collected before that deadline
may be evaluated, with scores restricted to grids whose raw archives reached the window
end. Immature grids retain publication status and preview counts but receive no scores.
Select the last successfully collected complete bundle before the deadline if no earlier
fully mature bundle was obtained; retain all attempt hashes and reasons, and do not
inspect scores while selecting. Report no-capture and no-publication slots explicitly.

`campaign_evaluate` emits one exclusively created, identity-bound slot report.
`campaign_summary.summarize` accepts all six ordered terminal slot outcomes, retains
missingness and uses only the final publication per grid. Its descriptive deltas
weight each issue day equally after averaging grid-level absolute/vector errors within
that day, stratified by grid, parameter, lead, method and accumulation duration.
Correlated 72-hour windows and spatial dependence preclude independent-hour inference;
the small campaign does not establish a universal accuracy gain.
