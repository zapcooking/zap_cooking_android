package cooking.zap.app.ui.screen

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cooking.zap.app.R
import cooking.zap.app.auth.BackupCrypto
import cooking.zap.app.auth.BackupPinProblem
import cooking.zap.app.viewmodel.GoogleAuthViewModel

private const val TAG = "GoogleAuth"

@Composable
fun GoogleAuthScreen(
    viewModel: GoogleAuthViewModel,
    onCancel: () -> Unit,
    onSignInAnotherWay: () -> Unit,
    onDone: (isNewAccount: Boolean) -> Unit
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsState()
    val webClientId = stringResource(R.string.google_web_client_id)
    var openedHelp by rememberSaveable { mutableStateOf(PinHelp.None) }
    // Only over the PIN screen: if Android restarts the app, sign-in starts over.
    val help = if (state is GoogleAuthViewModel.State.EnterPinForRestore) openedHelp else PinHelp.None
    val closeHelp = { openedHelp = if (openedHelp == PinHelp.NewAccount) PinHelp.Forgot else PinHelp.None }

    BackHandler(enabled = help != PinHelp.None) { closeHelp() }

    LaunchedEffect(Unit) {
        Log.d(TAG, "GoogleAuthScreen LaunchedEffect(Unit) fired, state=${state::class.simpleName}, contextClass=${context.javaClass.simpleName}, webClientIdLen=${webClientId.length}")
        if (state is GoogleAuthViewModel.State.Idle) {
            val activity = context as? ComponentActivity
            if (activity == null) {
                Log.w(TAG, "context is not a ComponentActivity — cancelling")
                onCancel()
                return@LaunchedEffect
            }
            if (webClientId.isBlank()) {
                Log.w(TAG, "google_web_client_id is blank — cancelling")
                onCancel()
                return@LaunchedEffect
            }
            viewModel.beginSignIn(activity, webClientId)
        }
    }

    LaunchedEffect(state) {
        Log.d(TAG, "GoogleAuthScreen state changed -> ${state::class.simpleName}")
        val current = state
        if (current is GoogleAuthViewModel.State.Done) {
            Log.d(TAG, "calling onDone(isNewAccount=${current.isNewAccount})")
            onDone(current.isNewAccount)
            viewModel.reset()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (help != PinHelp.None) {
            PinHelpPage(
                page = help,
                onSignInAnotherWay = onSignInAnotherWay,
                onStartNewAccount = { openedHelp = PinHelp.NewAccount },
                onGoBack = closeHelp
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    // Outside the scroll, so text never slides under the back arrow.
                    .statusBarsPadding()
                    .padding(top = 56.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 32.dp, end = 32.dp, bottom = 64.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Header()
                Spacer(Modifier.height(32.dp))

                when (val s = state) {
                    GoogleAuthViewModel.State.Idle,
                    GoogleAuthViewModel.State.SigningIn,
                    GoogleAuthViewModel.State.CheckingDrive,
                    GoogleAuthViewModel.State.Working -> {
                        LoadingBlock(
                            label = when (s) {
                                GoogleAuthViewModel.State.SigningIn -> stringResource(R.string.google_auth_signing_in)
                                GoogleAuthViewModel.State.CheckingDrive -> stringResource(R.string.google_auth_checking_drive)
                                GoogleAuthViewModel.State.Working -> stringResource(R.string.google_auth_working)
                                else -> stringResource(R.string.google_auth_starting)
                            }
                        )
                    }

                    is GoogleAuthViewModel.State.SetupPin -> SetupPinBlock(
                        state = s,
                        onSubmitEntry = { pin -> viewModel.submitSetupPinEntry(pin) },
                        onSubmitConfirm = { pin ->
                            val activity = context as? ComponentActivity ?: return@SetupPinBlock
                            viewModel.submitSetupPinConfirm(pin, activity)
                        },
                        onBackToEntry = { viewModel.backToSetupEntry() }
                    )

                    is GoogleAuthViewModel.State.EnterPinForRestore -> RestorePinBlock(
                        problem = s.problem,
                        onForgot = { openedHelp = PinHelp.Forgot },
                        onSubmit = { pin ->
                            val activity = context as? ComponentActivity ?: return@RestorePinBlock
                            viewModel.submitRestorePin(pin, activity)
                        }
                    )

                    is GoogleAuthViewModel.State.Choose -> ChooseBlock(
                        backups = s.backups,
                        someMissing = s.someMissing,
                        onRetryMissing = {
                            val activity = context as? ComponentActivity ?: return@ChooseBlock
                            viewModel.retryMissingBackups(activity)
                        },
                        onTryAnotherPin = { viewModel.tryAnotherPin() },
                        onRestore = { viewModel.restoreAccount(it.fileId) },
                        onCreate = {
                            val activity = context as? ComponentActivity ?: return@ChooseBlock
                            viewModel.createAnotherAccount(activity)
                        }
                    )

                    is GoogleAuthViewModel.State.Error -> {
                        // The provider's text is the only thing this card used to
                        // say, and it is written for us, not for a member: it
                        // reports "cancelled" for failures nobody caused and can
                        // name a reverse-DNS credential type. It stays — it is what
                        // let us find the mechanism behind the original report —
                        // but it is demoted under a headline that is true of every
                        // branch. Only under a sign-in failure, though: this same
                        // state also carries PIN, restore, create and Drive-listing
                        // failures, which happen after the member has signed in.
                        if (s.duringSignIn) {
                            Text(
                                text = stringResource(R.string.google_auth_error_headline),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        Text(
                            text = s.message,
                            style = if (s.duringSignIn) {
                                MaterialTheme.typography.bodySmall
                            } else {
                                MaterialTheme.typography.bodyMedium
                            },
                            color = if (s.duringSignIn) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(24.dp))
                        Button(
                            // reset() alone only returns us to Idle, and the
                            // LaunchedEffect(Unit) above does not re-fire on a state
                            // change — so Retry has to start the flow itself or it
                            // strands the member on the "Starting…" spinner.
                            onClick = {
                                val activity = context as? ComponentActivity ?: return@Button
                                Log.d(TAG, "retry tapped")
                                viewModel.reset()
                                viewModel.beginSignIn(activity, webClientId)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.btn_retry))
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.btn_cancel))
                        }
                    }

                    is GoogleAuthViewModel.State.Done -> {
                        LoadingBlock(label = stringResource(R.string.google_auth_working))
                    }
                }
            }
        }

        IconButton(
            onClick = {
                Log.d(TAG, "back arrow tapped")
                if (help != PinHelp.None) {
                    closeHelp()
                    return@IconButton
                }
                viewModel.reset()
                onCancel()
            },
            modifier = Modifier
                .align(Alignment.TopStart)
                .statusBarsPadding()
                .padding(8.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.cd_back)
            )
        }
    }
}

@Composable
private fun Header() {
    Icon(
        painter = painterResource(R.drawable.ic_wisp_logo),
        contentDescription = stringResource(R.string.onboarding_wisp_logo),
        tint = Color.Unspecified,
        modifier = Modifier
            .size(96.dp)
            .drawBehind {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.Black,
                            Color.Black.copy(alpha = 0.6f),
                            Color.Transparent
                        ),
                        radius = size.minDimension * 0.65f
                    ),
                    radius = size.minDimension * 0.65f
                )
            }
    )
    Text(
        text = stringResource(R.string.auth_wisp),
        style = MaterialTheme.typography.titleLarge.copy(
            fontFamily = cooking.zap.app.ui.theme.WispBodyFont,
            fontSize = 36.sp,
            fontWeight = FontWeight.W500
        ),
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun LoadingBlock(label: String) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(16.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun BlockTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() }
    )
}

@Composable
private fun BlockBody(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
}

@Composable
private fun SetupPinBlock(
    state: GoogleAuthViewModel.State.SetupPin,
    onSubmitEntry: (String) -> Unit,
    onSubmitConfirm: (String) -> Unit,
    onBackToEntry: () -> Unit
) {
    var pin by remember(state.step) { mutableStateOf("") }
    val isEntry = state.step == GoogleAuthViewModel.SetupStep.Enter
    val submit = {
        if (BackupCrypto.isValidNewPin(pin)) {
            if (isEntry) onSubmitEntry(pin) else onSubmitConfirm(pin)
        }
    }

    BlockTitle(stringResource(if (isEntry) R.string.pin_setup_title else R.string.pin_confirm_title))
    Spacer(Modifier.height(8.dp))
    BlockBody(stringResource(if (isEntry) R.string.pin_setup_body else R.string.pin_confirm_body))
    if (isEntry) {
        Spacer(Modifier.height(12.dp))
        BlockBody(stringResource(R.string.pin_setup_use))
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.pin_setup_warning),
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(12.dp))
        BlockBody(stringResource(R.string.pin_setup_save_key))
    }

    Spacer(Modifier.height(20.dp))
    PinField(
        value = pin,
        onChange = { pin = it },
        hint = stringResource(R.string.pin_new_hint),
        errorText = if (isEntry && state.mismatch) stringResource(R.string.pin_mismatch) else null,
        // The keyboard would cover the warning before anyone could read it.
        autoFocus = !isEntry || state.mismatch,
        onSubmit = submit
    )

    Spacer(Modifier.height(20.dp))
    Button(
        onClick = submit,
        enabled = BackupCrypto.isValidNewPin(pin),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.btn_continue))
    }

    if (!isEntry) {
        Spacer(Modifier.height(4.dp))
        TextButton(
            onClick = onBackToEntry,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.btn_back))
        }
    }
}

@Composable
private fun RestorePinBlock(
    problem: BackupPinProblem?,
    onForgot: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var pin by remember { mutableStateOf("") }
    // Restoring takes 4 to 8 digits: older backups have shorter PINs.
    val submit = { if (BackupCrypto.isValidPin(pin)) onSubmit(pin) }

    BlockTitle(stringResource(R.string.pin_restore_title))
    Spacer(Modifier.height(8.dp))
    BlockBody(stringResource(R.string.pin_restore_body))

    Spacer(Modifier.height(20.dp))
    PinField(
        value = pin,
        onChange = { pin = it },
        hint = stringResource(R.string.pin_restore_hint),
        errorText = when (problem) {
            null -> null
            BackupPinProblem.DidNotOpen -> stringResource(R.string.pin_restore_did_not_open)
            BackupPinProblem.NoneLoaded -> stringResource(R.string.pin_restore_none_loaded)
            BackupPinProblem.SomeNotLoaded -> stringResource(R.string.pin_restore_some_not_loaded)
        },
        autoFocus = true,
        onSubmit = submit
    )

    Spacer(Modifier.height(20.dp))
    Button(
        onClick = submit,
        enabled = BackupCrypto.isValidPin(pin),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.btn_unlock))
    }
    Spacer(Modifier.height(4.dp))
    TextButton(
        onClick = onForgot,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.pin_restore_forgot))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinField(
    value: String,
    onChange: (String) -> Unit,
    hint: String,
    errorText: String?,
    autoFocus: Boolean,
    onSubmit: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    val bringIntoView = remember { BringIntoViewRequester() }

    LaunchedEffect(autoFocus, errorText) {
        if (autoFocus) {
            focusRequester.requestFocus()
            // Asked for by name: focus alone does nothing when the field already has it.
            keyboard?.show()
        }
        // On a small phone the message can be below the fold.
        if (errorText != null) bringIntoView.bringIntoView()
    }

    OutlinedTextField(
        value = value,
        onValueChange = { new -> onChange(new.filter { it.isDigit() }.take(8)) },
        singleLine = true,
        isError = errorText != null,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        keyboardActions = KeyboardActions(onDone = {
            keyboard?.hide()
            onSubmit()
        }),
        label = { Text(stringResource(R.string.pin_label)) },
        supportingText = {
            if (errorText != null) {
                Text(
                    text = errorText,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
            } else {
                Text(text = hint)
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .bringIntoViewRequester(bringIntoView)
    )
}

@Composable
private fun ChooseBlock(
    backups: List<GoogleAuthViewModel.BackupSummary>,
    someMissing: Boolean,
    onRetryMissing: () -> Unit,
    onTryAnotherPin: () -> Unit,
    onRestore: (GoogleAuthViewModel.BackupSummary) -> Unit,
    onCreate: () -> Unit
) {
    BlockTitle(stringResource(R.string.google_auth_choose_title_with_backups))
    Spacer(Modifier.height(8.dp))
    BlockBody(stringResource(R.string.google_auth_choose_body_with_backups))

    Spacer(Modifier.height(16.dp))
    if (someMissing) {
        Text(
            text = stringResource(R.string.google_auth_some_missing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center
        )
        TextButton(onClick = onRetryMissing) {
            Text(stringResource(R.string.google_auth_try_again))
        }
        Spacer(Modifier.height(8.dp))
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 280.dp)
    ) {
        items(backups, key = { it.npub }) { backup ->
            BackupRow(backup = backup, onClick = { onRestore(backup) })
            Spacer(Modifier.height(8.dp))
        }
    }

    Spacer(Modifier.height(8.dp))
    BlockBody(stringResource(R.string.google_auth_other_pin_note))
    TextButton(onClick = onTryAnotherPin) {
        Text(stringResource(R.string.google_auth_try_another_pin))
    }

    Spacer(Modifier.height(12.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
    Spacer(Modifier.height(20.dp))

    Button(
        onClick = onCreate,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(stringResource(R.string.google_auth_create_another))
    }
}

@Composable
private fun BackupRow(
    backup: GoogleAuthViewModel.BackupSummary,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                if (!backup.picture.isNullOrBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(backup.picture)
                            .crossfade(true)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize()
                    )
                }
            }
            Spacer(Modifier.size(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = backup.displayName?.takeIf { it.isNotBlank() }
                        ?: formatShortNpub(backup.npub),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

private fun formatShortNpub(npub: String): String {
    if (npub.length <= 18) return npub
    return npub.take(12) + "…" + npub.takeLast(6)
}
