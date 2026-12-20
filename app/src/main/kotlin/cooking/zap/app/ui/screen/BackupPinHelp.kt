package cooking.zap.app.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cooking.zap.app.R

/** The pages behind "Forgot backup PIN?". */
enum class PinHelp { None, Forgot, NewAccount }

/**
 * Neither page touches a backup. Both ways out lead to the sign-in choices the
 * app already has ("Continue with Nostr"): a private key, a signer, a new account.
 */
@Composable
internal fun PinHelpPage(
    page: PinHelp,
    onSignInAnotherWay: () -> Unit,
    onStartNewAccount: () -> Unit,
    onGoBack: () -> Unit
) {
    // Keyed, so the second page starts at its top.
    key(page) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // Outside the scroll, so text never slides under the back arrow.
                .statusBarsPadding()
                .padding(top = 56.dp)
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 32.dp)
        ) {
            when (page) {
                PinHelp.Forgot -> ForgotPin(onSignInAnotherWay, onStartNewAccount)
                PinHelp.NewAccount -> StartNewAccount(onSignInAnotherWay, onGoBack)
                PinHelp.None -> Unit
            }
        }
    }
}

@Composable
private fun ForgotPin(onSignInAnotherWay: () -> Unit, onStartNewAccount: () -> Unit) {
    Title(stringResource(R.string.forgot_pin_title))
    Body(stringResource(R.string.forgot_pin_intro))
    Spacer(Modifier.height(20.dp))

    Section(stringResource(R.string.forgot_pin_ways))
    Way(stringResource(R.string.forgot_pin_key_title), stringResource(R.string.forgot_pin_key_body))
    Way(stringResource(R.string.forgot_pin_signer_title), stringResource(R.string.forgot_pin_signer_body))
    Way(stringResource(R.string.forgot_pin_passkey_title), stringResource(R.string.forgot_pin_passkey_body))
    Way(stringResource(R.string.forgot_pin_device_title), stringResource(R.string.forgot_pin_device_body))
    Body(stringResource(R.string.forgot_pin_icloud))
    Spacer(Modifier.height(20.dp))
    Button(onClick = onSignInAnotherWay, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.forgot_pin_other_way))
    }
    Spacer(Modifier.height(28.dp))

    Section(stringResource(R.string.forgot_pin_two_accounts_title))
    Body(stringResource(R.string.forgot_pin_two_accounts_body))
    Spacer(Modifier.height(20.dp))

    Section(stringResource(R.string.forgot_pin_none_title))
    Body(stringResource(R.string.forgot_pin_none_body))
    Spacer(Modifier.height(12.dp))
    Body(stringResource(R.string.forgot_pin_keep_backup))
    Spacer(Modifier.height(20.dp))
    Section(stringResource(R.string.forgot_pin_cook_plus_title))
    Body(stringResource(R.string.forgot_pin_cook_plus_body))
    Spacer(Modifier.height(12.dp))
    TextButton(onClick = onStartNewAccount, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.forgot_pin_new_account))
    }
}

@Composable
private fun StartNewAccount(onCreate: () -> Unit, onGoBack: () -> Unit) {
    Title(stringResource(R.string.new_account_title))
    Body(stringResource(R.string.new_account_body))
    Spacer(Modifier.height(12.dp))
    Body(stringResource(R.string.new_account_cook_plus))
    Spacer(Modifier.height(24.dp))
    Button(onClick = onCreate, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.new_account_create))
    }
    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = onGoBack, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.new_account_go_back))
    }
}

@Composable
private fun Title(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics { heading() }
    )
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun Section(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.semantics { heading() }
    )
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun Way(title: String, body: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(Modifier.height(2.dp))
    Body(body)
    Spacer(Modifier.height(14.dp))
}

@Composable
private fun Body(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
