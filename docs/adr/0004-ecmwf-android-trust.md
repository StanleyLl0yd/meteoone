# ADR 0004: Supplemental Android trust for ECMWF Open Data

Status: Accepted
Date: 2026-12-04

## Context

The [native ARM64 Android 13 probe](https://github.com/StanleyLl0yd/meteoone/actions/runs/47294917383) reached a public HTTPS control and then failed certificate validation for `data.ecmwf.int` before receiving HTTP status. The [chain comparison](https://github.com/StanleyLl0yd/meteoone/actions/runs/47295755224) identified the public HARICA TLS RSA Root CA 2021 and reproduced the failure against the same Android system CA bundle. The recorded ECMWF field decoded successfully with the original Android JNI bundle.

## Decision

Use Android Network Security Configuration to trust the system CAs plus the public HARICA TLS RSA Root CA 2021 for the exact hostname `data.ecmwf.int`. All other provider hosts use system CAs. Android continues to validate the server name and chain, enforce HTTPS, and apply certificate transparency for the ECMWF host on supported platform versions.

The certificate is published by [HARICA](https://repo.harica.gr/certs/HARICA-TLS-Root-2021-RSA.der). The SHA-256 digest of its DER bytes is `d95d0e8eda79525bf9beb11b14d2100d3294985f0c62d9fabd9cd999eccb7b1d`.

## Consequences

The supplemental trust applies to one provider hostname on devices missing the roots. When ECMWF changes its CA chain, recheck compatibility and remove this supplemental anchor if the supported Android trust stores validate the replacement chain.

## 2026-12-11 ECC chain compatibility amendment

Physical v0.4.7 diagnostics and native Android API 33 runs [48600539698](https://github.com/StanleyLl0yd/meteoone/actions/runs/48600539698) and [48603229445](https://github.com/StanleyLl0yd/meteoone/actions/runs/48603229445) reported ECMWF index IO_TLS. The latter captured a valid public Linux TLS chain through GEANT TLS ECC 1 to HARICA TLS ECC Root CA 2021, leaf valid from 2026-12-01 to 2027-06-18. This makes missing ECC trust the testable hypothesis; the TLS category alone does not establish the Android root cause. The AWS replica probe returned HTTP 503 and is not adopted.

Extend the existing exact-host supplemental trust policy to the public HARICA TLS ECC Root CA 2021 while retaining the existing RSA root for compatibility with the earlier observed chain. The ECC PEM is copied from the Debian system CA bundle, independently identified by [Mozilla CCADB inclusion case 00000730](https://ccadb.my.salesforce-sites.com/mozilla/PrintViewForCase?CaseNumber=00000730) and the [HARICA public 2021 hierarchy announcement](https://news.harica.gr/article/2021_harica_tls_roots/). Expected DER SHA-256: `3f99cc474acfce4dfed58794665e478d1547739f2e780f1bb4ca9b133097d401`. Preserve the exact hostname, system CAs, cleartext denial, platform hostname/chain validation and existing Certificate Transparency configuration. No user trust, globally added CA, leaf pin, bypass or new transport. Require checksum regression and the original strict native Android refresh gate on the exact candidate before integration; if it fails, do not claim a TLS fix. Physical #303 remains separate.
