# ADR 0004: Supplemental Android trust for ECMWF Open Data

Status: Accepted
Date: 2026-12-04

## Context

The [native ARM64 Android 13 probe](https://github.com/StanleyLl0yd/meteoone/actions/runs/47294917383) reached a public HTTPS control and then failed certificate validation for `data.ecmwf.int` before receiving HTTP status. The [chain comparison](https://github.com/StanleyLl0yd/meteoone/actions/runs/47295755224) identified the public HARICA TLS RSA Root CA 2021 and reproduced the failure against the same Android system CA bundle. The recorded ECMWF field decoded successfully with the original Android JNI bundle.

## Decision

Use Android Network Security Configuration to trust the system CAs plus the public HARICA TLS RSA Root CA 2021 for the exact hostname `data.ecmwf.int`. All other provider hosts use system CAs. Android continues to validate the server name and chain, enforce HTTPS, and apply certificate transparency for the ECMWF host on supported platform versions.

The certificate is published by [HARICA](https://repo.harica.gr/certs/HARICA-TLS-Root-2021-RSA.der). The SHA-256 digest of its DER bytes is `d95d0e8eda79525bf9beb11b14d2100d3294985f0c62d9fabd9cd999eccb7b1d`.

## Consequences

The supplemental trust applies to one provider hostname on devices missing the root. When ECMWF changes its CA chain, recheck compatibility and remove this supplemental anchor if the supported Android trust stores validate the replacement chain.
