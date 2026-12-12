package ai.closepaw.ui.settings

import ai.closepaw.R
import ai.closepaw.app.McpServerController
import ai.closepaw.rpc.RpcEndpoint
import ai.closepaw.rpc.RpcEnrollment
import ai.closepaw.rpc.RpcIdentity
import ai.closepaw.rpc.RpcSettingsStore
import ai.closepaw.ui.theme.closePaw
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "RPC" settings section: owner activation for the device-originated RPC channel
 * (design §5.5). Enrollment is one-shot — [RpcEnrollment.enroll] refuses once an
 * identity exists — so once [RpcSettingsStore.enrolledIdentity] is present this
 * section shows the enrolled identity, the enable switch and an endpoint
 * repoint form. An identity the receiver no longer accepts can be removed here
 * ([RpcSettingsStore.clearIdentity]) so the owner can enroll again; the
 * endpoint and CA stay saved across the removal.
 *
 * Token hygiene: the registration token lives only in plain [remember] state
 * (never rememberSaveable, never persisted, never logged), is snapshotted into
 * the enrollment coroutine, and the field is cleared the moment enrollment
 * starts, on success and failure alike.
 */
@Composable
internal fun RpcSettingsSection() {
    SettingsSection(title = stringResource(R.string.rpc_section_title)) {
        RpcChannelCard()
    }
}

@Composable
private fun RpcChannelCard() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(false) }
    var savedEndpoint by remember { mutableStateOf<RpcEndpoint?>(null) }
    var identity by remember { mutableStateOf<RpcIdentity?>(null) }
    var channelUrl by remember { mutableStateOf("") }
    var caText by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf(0) }
    var noticeRes by remember { mutableStateOf(0) }

    LaunchedEffect(context) {
        val (on, endpoint, enrolled) = withContext(Dispatchers.IO) {
            val store = RpcSettingsStore(context)
            Triple(store.isEnabled(), store.endpoint(), store.enrolledIdentity())
        }
        enabled = on
        savedEndpoint = endpoint
        identity = enrolled
        if (enrolled == null && endpoint != null) {
            channelUrl = endpoint.channelUrl
            caText = endpoint.caCertificateDerBase64
        }
    }

    val enrolledMessage = stringResource(R.string.rpc_enroll_success)
    val endpointSavedMessage = stringResource(R.string.rpc_endpoint_saved)

    fun reload() {
        scope.launch {
            val (on, endpoint, enrolled) = withContext(Dispatchers.IO) {
                val store = RpcSettingsStore(context)
                Triple(store.isEnabled(), store.endpoint(), store.enrolledIdentity())
            }
            enabled = on
            savedEndpoint = endpoint
            identity = enrolled
            // Mirror the LaunchedEffect pre-fill: after an in-place identity
            // removal the enrollment form must show the saved endpoint/CA
            // again without the owner leaving and re-entering this screen.
            if (enrolled == null && endpoint != null) {
                channelUrl = endpoint.channelUrl
                caText = endpoint.caCertificateDerBase64
            }
        }
    }

    fun enroll() {
        if (busy) return
        busy = true
        errorRes = 0
        noticeRes = 0
        // The token's 10-minute freshness window (RpcEnrollment) is anchored at
        // the moment the owner confirms enrollment with this tap.
        val tokenIssuedAtEpochMs = System.currentTimeMillis()
        val tokenSnapshot = token
        // Clear the field immediately: the token survives only as this
        // coroutine's local snapshot, whatever the outcome.
        token = ""
        val urlSnapshot = channelUrl
        val caSnapshot = caText
        scope.launch {
            val failureRes = withContext(Dispatchers.IO) {
                val store = RpcSettingsStore(context)
                val endpoint = try {
                    RpcEndpoint(urlSnapshot.trim(), normalizeCaCertificateInput(caSnapshot))
                        .also { store.setEndpoint(it) }
                } catch (e: Exception) {
                    return@withContext R.string.rpc_endpoint_invalid
                }
                try {
                    RpcEnrollment(context).enroll(tokenSnapshot, tokenIssuedAtEpochMs, endpoint)
                } catch (e: IllegalStateException) {
                    return@withContext if (e.message?.contains("already has an enrolled identity") == true) {
                        R.string.rpc_already_enrolled
                    } else {
                        R.string.rpc_enroll_failed
                    }
                } catch (e: IllegalArgumentException) {
                    // setEndpoint above already validated the endpoint and CA,
                    // so a require() failure inside enroll() is the token
                    // freshness window.
                    return@withContext R.string.rpc_token_stale
                } catch (e: Exception) {
                    return@withContext R.string.rpc_enroll_failed
                }
                store.setEnabled(true)
                McpServerController.sync(context)
                0
            }
            reload()
            busy = false
            if (failureRes == 0) {
                noticeRes = R.string.rpc_enroll_success
                Toast.makeText(context, enrolledMessage, Toast.LENGTH_SHORT).show()
            } else {
                errorRes = failureRes
            }
        }
    }

    val removedMessage = stringResource(R.string.rpc_identity_removed)

    fun removeIdentity() {
        if (busy) return
        busy = true
        errorRes = 0
        noticeRes = 0
        scope.launch {
            val removed = withContext(Dispatchers.IO) {
                val store = RpcSettingsStore(context)
                if (!store.clearIdentity()) return@withContext false
                store.setEnabled(false)
                McpServerController.sync(context)
                true
            }
            reload()
            busy = false
            if (removed) {
                Toast.makeText(context, removedMessage, Toast.LENGTH_SHORT).show()
            } else {
                errorRes = R.string.rpc_identity_remove_failed
            }
        }
    }

    fun repoint(url: String, ca: String) {
        if (busy) return
        busy = true
        errorRes = 0
        noticeRes = 0
        val urlSnapshot = url
        val caSnapshot = ca
        scope.launch {
            val failureRes = withContext(Dispatchers.IO) {
                val store = RpcSettingsStore(context)
                try {
                    RpcEndpoint(urlSnapshot.trim(), normalizeCaCertificateInput(caSnapshot))
                        .also { store.setEndpoint(it) }
                } catch (e: Exception) {
                    return@withContext R.string.rpc_endpoint_invalid
                }
                McpServerController.sync(context)
                0
            }
            reload()
            busy = false
            if (failureRes == 0) {
                noticeRes = R.string.rpc_endpoint_saved
                Toast.makeText(context, endpointSavedMessage, Toast.LENGTH_SHORT).show()
            } else {
                errorRes = failureRes
            }
        }
    }

    val status = when {
        busy -> ToolStatusUi(
            label = stringResource(R.string.rpc_status_enrolling_label),
            subtitle = stringResource(R.string.rpc_status_enrolling),
            tone = ToolStatusTone.Neutral,
            showSpinner = true,
        )
        identity == null -> ToolStatusUi(
            label = stringResource(R.string.rpc_status_not_enrolled_label),
            subtitle = stringResource(R.string.rpc_status_not_enrolled),
            tone = ToolStatusTone.Neutral,
        )
        enabled -> ToolStatusUi(
            label = stringResource(R.string.rpc_channel_on_label),
            subtitle = stringResource(R.string.rpc_channel_on),
            tone = ToolStatusTone.Warning,
        )
        else -> ToolStatusUi(
            label = stringResource(R.string.rpc_channel_off_label),
            subtitle = stringResource(R.string.rpc_channel_off),
            tone = ToolStatusTone.Neutral,
        )
    }

    val enrolledIdentity = identity
    val details: @Composable ColumnScope.() -> Unit = if (enrolledIdentity == null) {
        {
            RpcEnrollForm(
                channelUrl = channelUrl,
                onChannelUrlChange = { channelUrl = it },
                caText = caText,
                onCaTextChange = { caText = it },
                token = token,
                onTokenChange = { token = it },
                busy = busy,
                errorRes = errorRes,
                onEnroll = { enroll() },
            )
        }
    } else {
        {
            RpcIdentityDetails(
                identity = enrolledIdentity,
                endpoint = savedEndpoint,
                noticeRes = noticeRes,
                errorRes = errorRes,
                busy = busy,
                onRepoint = { url, ca -> repoint(url, ca) },
                onRemoveIdentity = { removeIdentity() },
            )
        }
    }

    ToolSettingsCard(
        title = stringResource(R.string.rpc_channel_title),
        status = status,
        switchChecked = enabled,
        onSwitchChange = { checked ->
            enabled = checked
            scope.launch {
                withContext(Dispatchers.IO) {
                    RpcSettingsStore(context).setEnabled(checked)
                    McpServerController.sync(context)
                }
            }
        },
        switchEnabled = identity != null && !busy,
        expanded = details,
    )
}

@Composable
private fun RpcEnrollForm(
    channelUrl: String,
    onChannelUrlChange: (String) -> Unit,
    caText: String,
    onCaTextChange: (String) -> Unit,
    token: String,
    onTokenChange: (String) -> Unit,
    busy: Boolean,
    @StringRes errorRes: Int,
    onEnroll: () -> Unit,
) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
    )
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.closePaw.spacing.sm)) {
        OutlinedTextField(
            value = channelUrl,
            onValueChange = onChannelUrlChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rpc_endpoint_label)) },
            placeholder = { Text(stringResource(R.string.rpc_endpoint_placeholder)) },
            singleLine = true,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        OutlinedTextField(
            value = caText,
            onValueChange = onCaTextChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rpc_ca_label)) },
            minLines = 3,
            maxLines = 6,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
        OutlinedTextField(
            value = token,
            onValueChange = onTokenChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rpc_token_label)) },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            shape = MaterialTheme.shapes.small,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        Text(
            text = stringResource(R.string.rpc_token_hint),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        if (errorRes != 0) {
            Text(
                text = stringResource(errorRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Button(
            onClick = onEnroll,
            enabled = !busy && channelUrl.isNotBlank() && caText.isNotBlank() && token.isNotBlank(),
        ) {
            Text(stringResource(R.string.rpc_enroll_button))
        }
    }
}

@Composable
private fun RpcIdentityDetails(
    identity: RpcIdentity,
    endpoint: RpcEndpoint?,
    @StringRes noticeRes: Int,
    @StringRes errorRes: Int,
    busy: Boolean,
    onRepoint: (String, String) -> Unit,
    onRemoveIdentity: () -> Unit,
) {
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = MaterialTheme.colorScheme.primary,
        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
    )
    val expires = remember(identity.notAfterEpochMs) {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(identity.notAfterEpochMs))
    }
    var repointUrl by remember(endpoint) { mutableStateOf(endpoint?.channelUrl ?: "") }
    var repointCa by remember(endpoint) { mutableStateOf(endpoint?.caCertificateDerBase64 ?: "") }
    Column(verticalArrangement = Arrangement.spacedBy(MaterialTheme.closePaw.spacing.sm)) {
        if (noticeRes != 0) {
            Text(
                text = stringResource(noticeRes),
                style = MaterialTheme.typography.bodySmall,
                color = secondary,
            )
        }
        if (errorRes != 0) {
            Text(
                text = stringResource(errorRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Text(
            text = stringResource(R.string.rpc_identity_rig, identity.rigId),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(R.string.rpc_identity_device, identity.deviceId),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(R.string.rpc_identity_key_version, identity.keyVersion),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            text = stringResource(R.string.rpc_identity_expires, expires),
            style = MaterialTheme.typography.bodySmall,
        )
        if (endpoint != null) {
            Text(
                text = stringResource(R.string.rpc_identity_endpoint, endpoint.channelUrl),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            text = stringResource(R.string.rpc_enrolled_note),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        Text(
            text = stringResource(R.string.rpc_endpoint_edit_title),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        OutlinedTextField(
            value = repointUrl,
            onValueChange = { repointUrl = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rpc_endpoint_label)) },
            placeholder = { Text(stringResource(R.string.rpc_endpoint_placeholder)) },
            singleLine = true,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        OutlinedTextField(
            value = repointCa,
            onValueChange = { repointCa = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.rpc_ca_label)) },
            minLines = 3,
            maxLines = 6,
            enabled = !busy,
            shape = MaterialTheme.shapes.small,
            colors = fieldColors,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
        Text(
            text = stringResource(R.string.rpc_endpoint_edit_hint),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        Button(
            onClick = { onRepoint(repointUrl, repointCa) },
            enabled = !busy && repointUrl.isNotBlank() && repointCa.isNotBlank(),
        ) {
            Text(stringResource(R.string.rpc_endpoint_save_button))
        }
        var confirmingRemove by remember { mutableStateOf(false) }
        Text(
            text = stringResource(R.string.rpc_remove_identity_title),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        Text(
            text = stringResource(R.string.rpc_remove_identity_note),
            style = MaterialTheme.typography.bodySmall,
            color = secondary,
        )
        if (!confirmingRemove) {
            TextButton(
                onClick = { confirmingRemove = true },
                enabled = !busy,
            ) {
                Text(
                    stringResource(R.string.rpc_remove_identity_button),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            Text(
                text = stringResource(R.string.rpc_remove_identity_confirm),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(MaterialTheme.closePaw.spacing.sm)) {
                Button(
                    onClick = {
                        confirmingRemove = false
                        onRemoveIdentity()
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(R.string.rpc_remove_identity_action))
                }
                TextButton(
                    onClick = { confirmingRemove = false },
                    enabled = !busy,
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        }
    }
}

/**
 * Accepts the CA certificate as PEM (with armor lines) or as raw DER Base64 and
 * returns the whitespace-free Base64 DER form [RpcEndpoint] stores. Validation
 * (parseable X.509, basicConstraints >= 0) stays in [RpcSettingsStore.setEndpoint].
 */
private fun normalizeCaCertificateInput(raw: String): String {
    val trimmed = raw.trim()
    val body = if (trimmed.contains("-----BEGIN")) {
        trimmed.substringAfter("-----BEGIN CERTIFICATE-----", "")
            .substringBefore("-----END CERTIFICATE-----")
    } else {
        trimmed
    }
    return body.filterNot { it.isWhitespace() }
}
