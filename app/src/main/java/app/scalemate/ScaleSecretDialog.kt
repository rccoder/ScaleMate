package app.scalemate

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import app.scalemate.xiaomi.XiaomiBleDevice
import app.scalemate.xiaomi.XiaomiFailure
import app.scalemate.xiaomi.XiaomiKeyProviders
import app.scalemate.xiaomi.XiaomiStepResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SecretStage {
    CHOOSER,
    DISCLOSURE,
    LOGIN,
    CAPTCHA,
    EMAIL,
    DEVICES,
    MANUAL,
}

/**
 * Onboarding for scales whose weight broadcast needs a per-device secret.
 *
 * The first choice is signing in to the user's Xiaomi account inside the app;
 * the app explains exactly what it sends and reads before any request. The
 * second choice keeps the original PC export and paste flow.
 */
@Composable
internal fun ScaleSecretDialog(
    modelName: String,
    onDismiss: () -> Unit,
    onConfirm: (ByteArray?) -> Unit,
) {
    var stage by remember { mutableStateOf(SecretStage.CHOOSER) }
    var busy by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var captcha by remember { mutableStateOf<ByteArray?>(null) }
    var captchaInput by remember { mutableStateOf("") }
    var emailHint by remember { mutableStateOf<String?>(null) }
    var emailInput by remember { mutableStateOf("") }
    var devices by remember { mutableStateOf<List<XiaomiBleDevice>>(emptyList()) }
    var keyText by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var keyErrorRes by remember { mutableStateOf<Int?>(null) }
    var keyErrorLength by remember { mutableIntStateOf(0) }

    val provider = remember { XiaomiKeyProviders.create() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    DisposableEffect(provider) {
        onDispose { provider.reset() }
    }

    fun failureRes(kind: XiaomiFailure): Int = when (kind) {
        XiaomiFailure.NETWORK -> R.string.s400_network_error
        XiaomiFailure.INVALID_CREDENTIALS -> R.string.s400_invalid_credentials
        XiaomiFailure.CAPTCHA -> R.string.s400_captcha_error
        XiaomiFailure.EMAIL_CODE -> R.string.s400_email_error
        XiaomiFailure.REGION -> R.string.s400_region_error
        XiaomiFailure.NO_DEVICES -> R.string.s400_no_devices_error
        XiaomiFailure.API -> R.string.s400_api_error
        XiaomiFailure.UNKNOWN -> R.string.s400_unknown_error
    }

    fun resetFlow() {
        provider.reset()
        password = ""
        captcha = null
        captchaInput = ""
        emailHint = null
        emailInput = ""
        devices = emptyList()
        errorRes = null
    }

    fun openManual() {
        resetFlow()
        stage = SecretStage.MANUAL
    }

    fun request(
        onFailure: Int? = null,
        block: suspend () -> XiaomiStepResult,
    ) {
        if (busy) return
        busy = true
        errorRes = null
        scope.launch {
            val result = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                XiaomiStepResult.Failure(XiaomiFailure.UNKNOWN)
            }
            busy = false
            when (result) {
                is XiaomiStepResult.Failure -> errorRes = onFailure ?: failureRes(result.kind)
                is XiaomiStepResult.Captcha -> {
                    captcha = result.image
                    captchaInput = ""
                    stage = SecretStage.CAPTCHA
                }
                is XiaomiStepResult.EmailCode -> {
                    emailHint = result.hint
                    emailInput = ""
                    stage = SecretStage.EMAIL
                }
                is XiaomiStepResult.Devices -> {
                    devices = result.devices
                    stage = SecretStage.DEVICES
                }
                is XiaomiStepResult.Key -> {
                    password = ""
                    onConfirm(result.key)
                }
                XiaomiStepResult.Success -> Unit
            }
        }
    }

    fun goBack() {
        when (stage) {
            SecretStage.CHOOSER -> onDismiss()
            SecretStage.DISCLOSURE -> stage = SecretStage.CHOOSER
            SecretStage.LOGIN -> stage = SecretStage.DISCLOSURE
            SecretStage.CAPTCHA, SecretStage.EMAIL -> {
                resetFlow()
                stage = SecretStage.LOGIN
            }
            SecretStage.DEVICES -> {
                resetFlow()
                stage = SecretStage.CHOOSER
            }
            SecretStage.MANUAL -> stage = SecretStage.CHOOSER
        }
    }

    fun submitKey() {
        val normalized = normalizeSecret(keyText)
        when {
            normalized.isEmpty() -> {
                keyErrorRes = R.string.s400_key_required
                keyErrorLength = 0
            }
            normalized.any { it !in '0'..'9' && it !in 'a'..'f' } -> {
                keyErrorRes = R.string.s400_key_invalid_chars
                keyErrorLength = 0
            }
            normalized.length != 32 -> {
                keyErrorRes = R.string.s400_key_invalid_length
                keyErrorLength = normalized.length
            }
            else -> onConfirm(hexToBytes(normalized))
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            securePolicy = if (XiaomiKeyProviders.isMock) {
                SecureFlagPolicy.SecureOff
            } else {
                SecureFlagPolicy.SecureOn
            },
        ),
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (stage != SecretStage.CHOOSER) {
                        TextButton(onClick = { goBack() }, enabled = !busy) {
                            Text(stringResource(R.string.s400_back))
                        }
                    } else {
                        Spacer(Modifier.width(8.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.s400_close))
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (stage) {
                        SecretStage.CHOOSER -> ChooserStage(
                            modelName = modelName,
                            onLogin = { stage = SecretStage.DISCLOSURE },
                            onManual = { stage = SecretStage.MANUAL },
                            onSkip = { onConfirm(null) },
                        )
                        SecretStage.DISCLOSURE -> DisclosureStage(
                            onContinue = { stage = SecretStage.LOGIN },
                        )
                        SecretStage.LOGIN -> LoginStage(
                            username = username,
                            password = password,
                            showPassword = showPassword,
                            busy = busy,
                            errorRes = errorRes,
                            onUsername = { username = it },
                            onPassword = { password = it },
                            onTogglePassword = { showPassword = !showPassword },
                            onLogin = {
                                if (username.isNotBlank() && password.isNotEmpty()) {
                                    val chars = password.toCharArray()
                                    request { provider.login(username.trim(), chars, "cn") }
                                }
                            },
                            onManual = { openManual() },
                        )
                        SecretStage.CAPTCHA -> CaptchaStage(
                            image = captcha,
                            code = captchaInput,
                            busy = busy,
                            errorRes = errorRes,
                            onCode = { captchaInput = it },
                            onSubmit = {
                                if (captchaInput.isNotBlank()) {
                                    request { provider.submitCaptcha(captchaInput) }
                                }
                            },
                            onRestart = {
                                resetFlow()
                                stage = SecretStage.LOGIN
                            },
                        )
                        SecretStage.EMAIL -> EmailStage(
                            hint = emailHint,
                            code = emailInput,
                            busy = busy,
                            errorRes = errorRes,
                            onCode = { emailInput = it },
                            onSubmit = {
                                if (emailInput.isNotBlank()) {
                                    request { provider.submitEmailCode(emailInput) }
                                }
                            },
                            onRestart = {
                                resetFlow()
                                stage = SecretStage.LOGIN
                            },
                        )
                        SecretStage.DEVICES -> DevicesStage(
                            devices = devices,
                            busy = busy,
                            errorRes = errorRes,
                            onSelect = { device ->
                                request(onFailure = R.string.s400_key_fetch_error) {
                                    provider.fetchBeaconKey(device)
                                }
                            },
                            onRetry = { request { provider.listDevices() } },
                            onManual = { openManual() },
                        )
                        SecretStage.MANUAL -> ManualStage(
                            modelName = modelName,
                            text = keyText,
                            show = showKey,
                            errorRes = keyErrorRes,
                            errorLength = keyErrorLength,
                            onText = {
                                keyText = it
                                keyErrorRes = null
                            },
                            onToggleShow = { showKey = !showKey },
                            onPaste = {
                                clipboard.getText()?.text?.let {
                                    keyText = it
                                    keyErrorRes = null
                                }
                            },
                            onSubmit = { submitKey() },
                            onSkip = { onConfirm(null) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChooserStage(
    modelName: String,
    onLogin: () -> Unit,
    onManual: () -> Unit,
    onSkip: () -> Unit,
) {
    Text(
        stringResource(R.string.s400_key_title, modelName),
        style = MaterialTheme.typography.headlineSmall,
    )
    Text(stringResource(R.string.s400_chooser_intro), style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(4.dp))
    Card(onClick = onLogin, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.s400_chooser_login_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.s400_chooser_recommended),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                stringResource(R.string.s400_chooser_login_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Card(onClick = onManual, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(R.string.s400_chooser_manual_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(R.string.s400_chooser_manual_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Text(
        stringResource(R.string.s400_key_skip_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(onClick = onSkip) {
        Text(stringResource(R.string.s400_key_skip))
    }
}

@Composable
private fun DisclosureStage(onContinue: () -> Unit) {
    Text(stringResource(R.string.s400_disclosure_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.s400_disclosure_account), style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.s400_disclosure_read), style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.s400_disclosure_keep), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(R.string.s400_disclosure_risk),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.s400_disclosure_continue))
    }
}

@Composable
private fun LoginStage(
    username: String,
    password: String,
    showPassword: Boolean,
    busy: Boolean,
    errorRes: Int?,
    onUsername: (String) -> Unit,
    onPassword: (String) -> Unit,
    onTogglePassword: () -> Unit,
    onLogin: () -> Unit,
    onManual: () -> Unit,
) {
    Text(stringResource(R.string.s400_login_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.s400_login_intro), style = MaterialTheme.typography.bodyMedium)
    OutlinedTextField(
        value = username,
        onValueChange = onUsername,
        label = { Text(stringResource(R.string.s400_login_username)) },
        singleLine = true,
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = password,
        onValueChange = onPassword,
        label = { Text(stringResource(R.string.s400_login_password)) },
        singleLine = true,
        enabled = !busy,
        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = onTogglePassword, enabled = !busy) {
                Text(stringResource(if (showPassword) R.string.s400_key_hide else R.string.s400_key_show))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    ErrorText(errorRes)
    Button(
        onClick = onLogin,
        enabled = !busy && username.isNotBlank() && password.isNotEmpty(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.s400_login_action))
    }
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.s400_login_loading), style = MaterialTheme.typography.bodySmall)
        }
    }
    Text(
        stringResource(R.string.s400_login_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    TextButton(onClick = onManual, enabled = !busy) {
        Text(stringResource(R.string.s400_login_manual))
    }
}

@Composable
private fun CaptchaStage(
    image: ByteArray?,
    code: String,
    busy: Boolean,
    errorRes: Int?,
    onCode: (String) -> Unit,
    onSubmit: () -> Unit,
    onRestart: () -> Unit,
) {
    Text(stringResource(R.string.s400_captcha_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.s400_captcha_intro), style = MaterialTheme.typography.bodyMedium)
    val bitmap = remember(image) {
        image?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
    }
    var enlarged by remember { mutableStateOf(false) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = stringResource(R.string.s400_captcha_image_desc),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxWidth()
                .height(if (enlarged) 360.dp else 220.dp)
                .clickable { enlarged = !enlarged },
            filterQuality = FilterQuality.Medium,
        )
        TextButton(onClick = { enlarged = !enlarged }) {
            Text(
                stringResource(
                    if (enlarged) R.string.s400_captcha_shrink else R.string.s400_captcha_enlarge,
                ),
            )
        }
    }
    OutlinedTextField(
        value = code,
        onValueChange = onCode,
        label = { Text(stringResource(R.string.s400_captcha_label)) },
        singleLine = true,
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
    ErrorText(errorRes)
    Button(
        onClick = onSubmit,
        enabled = !busy && code.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.s400_captcha_action))
    }
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.s400_login_loading), style = MaterialTheme.typography.bodySmall)
        }
    }
    TextButton(onClick = onRestart, enabled = !busy) {
        Text(stringResource(R.string.s400_captcha_restart))
    }
}

@Composable
private fun EmailStage(
    hint: String?,
    code: String,
    busy: Boolean,
    errorRes: Int?,
    onCode: (String) -> Unit,
    onSubmit: () -> Unit,
    onRestart: () -> Unit,
) {
    Text(stringResource(R.string.s400_email_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.s400_email_intro), style = MaterialTheme.typography.bodyMedium)
    if (!hint.isNullOrBlank()) {
        Text(
            stringResource(R.string.s400_email_hint, hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    OutlinedTextField(
        value = code,
        onValueChange = onCode,
        label = { Text(stringResource(R.string.s400_email_label)) },
        singleLine = true,
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
    ErrorText(errorRes)
    Button(
        onClick = onSubmit,
        enabled = !busy && code.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.s400_email_action))
    }
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.s400_login_loading), style = MaterialTheme.typography.bodySmall)
        }
    }
    TextButton(onClick = onRestart, enabled = !busy) {
        Text(stringResource(R.string.s400_email_restart))
    }
}

@Composable
private fun DevicesStage(
    devices: List<XiaomiBleDevice>,
    busy: Boolean,
    errorRes: Int?,
    onSelect: (XiaomiBleDevice) -> Unit,
    onRetry: () -> Unit,
    onManual: () -> Unit,
) {
    Text(stringResource(R.string.s400_devices_title), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.s400_devices_intro), style = MaterialTheme.typography.bodyMedium)
    if (devices.isEmpty() && busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.s400_devices_loading), style = MaterialTheme.typography.bodySmall)
        }
    } else if (devices.isEmpty()) {
        Text(stringResource(R.string.s400_devices_empty), style = MaterialTheme.typography.bodyMedium)
    }
    devices.forEach { device ->
        Card(
            onClick = { if (!busy) onSelect(device) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    device.name.ifBlank { device.model.ifBlank { device.did } },
                    style = MaterialTheme.typography.titleMedium,
                )
                val detail = listOf(device.model, device.mac).filter { it.isNotBlank() }.joinToString(" · ")
                if (detail.isNotBlank()) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    ErrorText(errorRes)
    if (busy) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.height(20.dp).width(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.s400_key_loading), style = MaterialTheme.typography.bodySmall)
        }
    }
    TextButton(onClick = onRetry, enabled = !busy) {
        Text(stringResource(R.string.s400_devices_retry))
    }
    TextButton(onClick = onManual, enabled = !busy) {
        Text(stringResource(R.string.s400_devices_manual))
    }
}

@Composable
private fun ManualStage(
    modelName: String,
    text: String,
    show: Boolean,
    errorRes: Int?,
    errorLength: Int,
    onText: (String) -> Unit,
    onToggleShow: () -> Unit,
    onPaste: () -> Unit,
    onSubmit: () -> Unit,
    onSkip: () -> Unit,
) {
    val toolUrl = stringResource(R.string.s400_tool_url)
    val uriHandler = LocalUriHandler.current
    Text(
        stringResource(R.string.s400_manual_title, modelName),
        style = MaterialTheme.typography.headlineSmall,
    )
    Text(stringResource(R.string.s400_manual_intro), style = MaterialTheme.typography.bodyMedium)
    Text(stringResource(R.string.s400_key_step_1), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.s400_key_step_2), style = MaterialTheme.typography.bodySmall)
    Text(
        stringResource(R.string.s400_tool_label),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    SelectionContainer {
        Text(
            toolUrl,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    TextButton(onClick = { uriHandler.openUri(toolUrl) }) {
        Text(stringResource(R.string.s400_tool_open))
    }
    Text(stringResource(R.string.s400_key_step_3), style = MaterialTheme.typography.bodySmall)
    Text(stringResource(R.string.s400_key_step_4), style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(
        value = text,
        onValueChange = onText,
        label = { Text(stringResource(R.string.s400_key_label)) },
        placeholder = { Text(stringResource(R.string.s400_key_placeholder)) },
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        isError = errorRes != null,
        supportingText = errorRes?.let { resource ->
            { Text(stringResource(resource, errorLength)) }
        },
        trailingIcon = {
            TextButton(onClick = onToggleShow) {
                Text(stringResource(if (show) R.string.s400_key_hide else R.string.s400_key_show))
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    TextButton(onClick = onPaste) {
        Text(stringResource(R.string.s400_key_paste))
    }
    Text(
        stringResource(R.string.s400_key_security),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = onSubmit, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.s400_key_save))
    }
    TextButton(onClick = onSkip) {
        Text(stringResource(R.string.s400_key_skip))
    }
}

@Composable
private fun ErrorText(resource: Int?) {
    if (resource != null) {
        Text(
            stringResource(resource),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
}

private fun normalizeSecret(value: String): String =
    value.trim()
        .removePrefix("0x")
        .removePrefix("0X")
        .filterNot { it.isWhitespace() || it == ':' || it == '-' }
        .lowercase()

private fun hexToBytes(value: String): ByteArray =
    ByteArray(value.length / 2) { index ->
        value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
