# Frozen public-grid pilot: first mature paired evaluation

Research-only immutable evidence. No private device data, production changes, or store artifacts. Original action ZIP bytes are preserved on this dedicated ref rather than merged into production history. Capture protocol: `research/forecast_benchmark/PROSPECTIVE_PILOT_20261210.md`; evaluator: `52665acf54e18b7e1f374d1e5daca0ddefe0a271`. Original capture run 48507915150; first mature truth and scoring run 50648087501 (job 156283151948), 2026-12-20. The Dec13 attempt found both sources immature and computed no scores. No replacement capture or station selection.

| Original archive | Actions artifact | SHA-256 |
| --- | ---: | --- |
| capture.zip | 16384424840 | 87cf0d33392c2afd8728e91b693b206c1c0dcc4b95548a18c4195b5a43c25875 |
| truth.zip | 17375370751 | 9d83a6301f1e0b799e6cfd8b8b3d2388a1d5e9e8c450862fc4b5052f59171dc5 |
| result.zip | 17374424650 | d3314d36895691da177e7bdfa7054e61b57738e92ff4c674765f36fc961ba290 |

Inner capture SHA-256 9b02830eb50f3250b18747420b157707662065fdd9aefb8d8fa6ffc3a57de115; truth TSV 11edb7c0f51a47fc3e5f36648331dcd9a09d4b00cee08931eb8f02fe5ebe364e; result JSON 29d9947aab91af281359f771bd40f2db2893b69dbddb421a19cc47f8d2ae5cee. Python scorer checked raw source manifest, fixed stations, times, hashes and coverage. Both stations' raw records reached 2026-12-16 19:00Z, after the required 2026-12-13 08:30:01Z.

## Results (descriptive, count-weighted across the four lead buckets)

All metrics computed on identical five-way paired keys; lower MAE/mean vector error is better. Delivered exactly equals the unchanged equal-family baseline. All six forecast sources succeeded at both grids; all five variants had 72 forecast positions. Full parameter/lead/interval results and missingness are preserved in result.zip. Values rounded only here.

| Grid, parameter | Common / possible | Delivered=equal | IFS | ICON | GFS |
| --- | ---: | ---: | ---: | ---: | ---: |
| Berlin temperature MAE °C | 64/72 | 0.795 | 1.263 | 0.931 | 0.833 |
| Berlin pressure MAE hPa | 64/72 | 0.960 | 1.048 | 1.048 | 1.604 |
| Berlin wind mean vector error m/s | 64/72 | 2.053 | 2.216 | 2.472 | 2.276 |
| Reykjavik temperature MAE °C | 43/72 | 1.843 | 1.016 | 2.747 | 2.021 |
| Reykjavik pressure | 0/72 | unavailable | unavailable | unavailable | unavailable |
| Reykjavik wind mean vector error m/s | 43/72 | 3.397 | 2.547 | 5.001 | 3.368 |
| Berlin 24h precipitation MAE mm (research sum only) | 2/48 | 2.500 | 2.600 | 2.250 | 4.150 |

No exact-duration common precipitation samples. Two Berlin 24h sums are not hourly production evidence; Reykjavik had no precipitation truth. Do not equate missing precipitation with zero. Only two predefined public grids and one forecast issue each; correlated hours are not independent replicates. The Berlin result is positive descriptively; Reykjavik shows material degradation versus IFS. No statistical superiority, generalization, calibrated confidence or adaptive-weight tuning claim. Future evaluation needs a fresh predeclared multi-issue window, broader regions and blocked uncertainty; preserve current equal fallback.
