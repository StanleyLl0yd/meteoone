package com.sl.meteoone

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sl.meteoone.forecast.repository.ForecastDiagnosticReport

@Composable
internal fun SettingsContent(
    modifier: Modifier,
    diagnosticAvailable: Boolean,
    diagnosticRunning: Boolean,
    diagnosticReport: ForecastDiagnosticReport?,
    foregroundTiming: ForegroundRefreshTiming?,
    onRunDiagnostics: () -> Unit,
    onClearDiagnostics: () -> Unit,
    readPassiveReport: suspend () -> String,
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val appVersion = remember(context) { readAppVersion(context) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SettingsSectionHeading(
                title = stringResource(R.string.settings_about_title),
                body = stringResource(
                    R.string.settings_version,
                    appVersion.name ?: stringResource(R.string.value_unavailable),
                    appVersion.code,
                ),
            )
        }

        item {
            SettingsCard(
                title = stringResource(R.string.settings_privacy_title),
                body = stringResource(R.string.settings_privacy_body),
            ) {
                SettingsLink(
                    label = stringResource(R.string.settings_open_privacy_policy),
                    onClick = { uriHandler.openUri(PRIVACY_POLICY_URL) },
                )
            }
        }

        item {
            SettingsCard(
                title = stringResource(R.string.settings_offline_title),
                body = stringResource(R.string.settings_offline_body),
            )
        }

        item {
            SettingsCard(
                title = stringResource(R.string.diagnostics_title),
                body = stringResource(R.string.diagnostics_privacy),
            ) {
                if (diagnosticAvailable) {
                    TextButton(
                        onClick = onRunDiagnostics,
                        enabled = !diagnosticRunning,
                    ) {
                        Text(
                            stringResource(
                                if (diagnosticRunning) {
                                    R.string.diagnostics_running
                                } else {
                                    R.string.diagnostics_run
                                },
                            ),
                        )
                    }
                } else {
                    Text(stringResource(R.string.diagnostics_select_location))
                }
                val version = appVersion.name ?: "unknown"
                val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
                val explicit = diagnosticReport?.sanitizedText(version, abi)
                explicit?.let { Text(text = it, style = MaterialTheme.typography.bodySmall) }
                TextButton(
                    onClick = {
                        scope.launch {
                            val passive = readPassiveReport()
                            val header = "MeteoOne passive report\nVersion: $version\nABI: $abi\n"
                            clipboard.setText(AnnotatedString(
                                header + passive + (foregroundTiming?.sanitizedText() ?: "") +
                                    (explicit?.let { "\nPrevious explicit diagnostic\n$it" } ?: ""),
                            ))
                        }
                    },
                ) {
                    Text(stringResource(R.string.diagnostics_copy))
                }
                if (diagnosticReport != null) {
                    TextButton(onClick = onClearDiagnostics) {
                        Text(stringResource(R.string.diagnostics_clear))
                    }
                }
            }
        }

        item {
            SettingsSectionHeading(
                title = stringResource(R.string.settings_sources_title),
                body = stringResource(R.string.settings_sources_explanation),
            )
        }

        item {
            SettingsSourceCard(
                title = stringResource(R.string.settings_source_open_meteo_title),
                body = stringResource(R.string.settings_source_open_meteo_body),
                linkLabel = stringResource(R.string.settings_source_details),
                onOpen = { uriHandler.openUri(OPEN_METEO_URL) },
            )
        }

        item {
            SettingsSourceCard(
                title = stringResource(R.string.settings_source_noaa_title),
                body = stringResource(R.string.settings_source_noaa_body),
                linkLabel = stringResource(R.string.settings_source_details),
                onOpen = { uriHandler.openUri(NOAA_NOMADS_URL) },
            )
        }

        item {
            SettingsSourceCard(
                title = stringResource(R.string.settings_source_ghcnh_title),
                body = stringResource(R.string.settings_source_ghcnh_body),
                linkLabel = stringResource(R.string.settings_source_details),
                onOpen = { uriHandler.openUri(GHCNH_URL) },
            )
        }

        item {
            SettingsSourceCard(
                title = stringResource(R.string.settings_source_ecmwf_title),
                body = stringResource(R.string.settings_source_ecmwf_body),
                linkLabel = stringResource(R.string.settings_source_details),
                onOpen = { uriHandler.openUri(ECMWF_OPEN_DATA_URL) },
            )
        }

        item {
            SettingsSourceCard(
                title = stringResource(R.string.settings_source_dwd_title),
                body = stringResource(R.string.settings_source_dwd_body),
                linkLabel = stringResource(R.string.settings_source_details),
                onOpen = { uriHandler.openUri(DWD_OPEN_DATA_URL) },
            )
        }

        item {
            SettingsCard(
                title = stringResource(R.string.settings_project_title),
                body = stringResource(R.string.settings_project_body),
            ) {
                SettingsLink(
                    label = stringResource(R.string.settings_open_project),
                    onClick = { uriHandler.openUri(PROJECT_URL) },
                )
            }
        }
    }
}

@Composable
private fun SettingsSectionHeading(
    title: String,
    body: String,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            modifier = Modifier.semantics { heading() },
            text = title,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            modifier = Modifier.padding(top = 4.dp),
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    body: String,
    content: (@Composable () -> Unit)? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                modifier = Modifier.semantics { heading() },
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                modifier = Modifier.padding(top = 6.dp),
                text = body,
                style = MaterialTheme.typography.bodyMedium,
            )
            content?.invoke()
        }
    }
}

@Composable
private fun SettingsSourceCard(
    title: String,
    body: String,
    linkLabel: String,
    onOpen: () -> Unit,
) {
    SettingsCard(
        title = title,
        body = body,
    ) {
        SettingsLink(
            label = linkLabel,
            onClick = onOpen,
        )
    }
}

@Composable
private fun SettingsLink(
    label: String,
    onClick: () -> Unit,
) {
    TextButton(
        modifier = Modifier.padding(top = 4.dp),
        onClick = onClick,
    ) {
        Text(label)
    }
}

private data class AppVersionInfo(
    val name: String?,
    val code: Long,
)

@Suppress("DEPRECATION")
private fun readAppVersion(context: Context): AppVersionInfo {
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode
    } else {
        packageInfo.versionCode.toLong()
    }
    return AppVersionInfo(
        name = packageInfo.versionName,
        code = versionCode,
    )
}

private const val PROJECT_URL = "https://github.com/StanleyLl0yd/meteoone"
private const val PRIVACY_POLICY_URL =
    "https://github.com/StanleyLl0yd/meteoone/blob/main/PRIVACY.md"
private const val OPEN_METEO_URL = "https://open-meteo.com/"
private const val NOAA_NOMADS_URL = "https://nomads.ncep.noaa.gov/"
private const val GHCNH_URL =
    "https://www.ncei.noaa.gov/products/global-historical-climatology-network-hourly"
private const val ECMWF_OPEN_DATA_URL = "https://www.ecmwf.int/en/forecasts/datasets/open-data"
private const val DWD_OPEN_DATA_URL = "https://opendata.dwd.de/"
