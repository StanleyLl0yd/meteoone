# Android toolchain baseline

Verified against protected main `946ca5d8` on 2026-12-29. The build files
remain authoritative when dependency automation changes a pin.

| Component | Configured value | Source |
| --- | --- | --- |
| Android Gradle Plugin | 9.5.3 | [Version catalog](../../gradle/libs.versions.toml) |
| Gradle distribution | 9.9.4, SHA-256 verified | [Wrapper](../../gradle/wrapper/gradle-wrapper.properties) |
| CI JDK | Temurin 17 | [CI](../../.github/workflows/ci.yml) |
| Kotlin plugin line | 2.4.21 | [Version catalog](../../gradle/libs.versions.toml) |
| Compose BOM | 2026.12.00 | [App dependencies](../../app/build.gradle.kts) |
| Activity Compose | 1.13.0 | [Version catalog](../../gradle/libs.versions.toml) |
| Room | 2.8.5 | [Database](../../core/database/build.gradle.kts) |
| KSP | 2.3.16 | [Version catalog](../../gradle/libs.versions.toml) |
| compileSdk | 37.1 | [App configuration](../../app/build.gradle.kts) |
| CI build tools | 37.0.0 | [CI](../../.github/workflows/ci.yml) |
| targetSdk | 36 | [App configuration](../../app/build.gradle.kts) |
| minSdk | 26 | [App configuration](../../app/build.gradle.kts) |

AGP 9 supplies built-in Kotlin for Android modules. The app does not apply
the legacy `org.jetbrains.kotlin.android` plugin. The Compose compiler
plugin follows the Kotlin catalog pin. Compose UI and Material 3 use the BOM.
Inspect resolved components with `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`
before recording individual versions.

Keep Kotlin at the verified line until the required Java/Kotlin CodeQL
extractor accepts the proposed compiler. See [the failing extraction](https://github.com/StanleyLl0yd/meteoone/actions/runs/52223333057/job/161494142597)
and [the separate Gradle update](https://github.com/StanleyLl0yd/meteoone/pull/372).
Room uses `room-runtime` without a separate KTX dependency.

## References

- [Built-in Kotlin](https://developer.android.com/build/migrate-to-built-in-kotlin)
- [Compose BOM](https://developer.android.com/develop/ui/compose/bom)
- [Room](https://developer.android.com/jetpack/androidx/releases/room)
