package com.jomurgel.pocketcasts.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewModelScope
import com.jomurgel.pocketcasts.AppGraph
import com.jomurgel.pocketcasts.NOT_AFFILIATED
import com.jomurgel.pocketcasts.TOOL_NAME
import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.SignInResult
import com.jomurgel.pocketcasts.data.api.AuthError
import com.jomurgel.pocketcasts.ui.components.SlowLogo
import com.jomurgel.pocketcasts.ui.components.TopBar
import com.jomurgel.pocketcasts.ui.theme.SlowStyle
import com.jomurgel.pocketcasts.ui.theme.SlowText
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SignInViewModel(private val authRepository: AuthRepository) : LightViewModel<Unit>() {

    data class UiState(
        val email: String = "",
        val password: String = "",
        val busy: Boolean = false,
        val error: String? = null,
        val done: Boolean = false,
        val passwordShown: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun setEmail(value: String) {
        _state.value = _state.value.copy(email = value.trim(), error = null)
    }

    fun setPassword(value: String) {
        _state.value = _state.value.copy(password = value, error = null)
    }

    fun togglePasswordShown() {
        _state.value = _state.value.copy(passwordShown = !_state.value.passwordShown)
    }

    fun signIn() {
        val current = _state.value
        if (current.busy) return
        if (current.email.isBlank() || current.password.isBlank()) {
            _state.value = current.copy(error = "Email and password are required.")
            return
        }
        _state.value = current.copy(busy = true, error = null)
        viewModelScope.launch {
            when (val result = authRepository.signIn(current.email, current.password)) {
                is SignInResult.Success ->
                    _state.value = _state.value.copy(busy = false, done = true)
                is SignInResult.Failure ->
                    _state.value = _state.value.copy(busy = false, error = result.error.toUserMessage())
            }
        }
    }
}

private fun AuthError.toUserMessage(): String = when (this) {
    is AuthError.InvalidCredentials -> "Sign in failed. Check your email and password."
    is AuthError.Network -> "No connection. Try again."
    is AuthError.Server -> "Pocket Casts is unavailable right now ($status)."
    is AuthError.SessionExpired -> "Session expired. Sign in again."
}

/**
 * The way in when there's no account on the phone. Home opens it and has
 * nothing to show behind it, so there's no back button; backing out closes
 * the tool.
 */
class SignInScreen(sealedActivity: SealedLightActivity) : SlowcastScreen<SignInViewModel>(sealedActivity) {

    override val viewModelClass: Class<SignInViewModel>
        get() = SignInViewModel::class.java

    override fun createViewModel() = SignInViewModel(AppGraph.authRepository(lightContext))

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()

        // An effect, not a call in the composable body: the body can run again
        // before this screen leaves, and each run would pop another screen.
        LaunchedEffect(state.done) {
            if (state.done) goBack(Unit)
        }

        Frame(
            showMiniPlayer = false,
            topBar = { TopBar(title = "Sign in", left = null, right = null) },
        ) {
            Column(Modifier.padding(start = 40.lp3Dp(), end = 80.lp3Dp(), top = 40.lp3Dp())) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(32.lp3Dp())) {
                    SlowLogo(widthPx = 167)
                    SlowText(TOOL_NAME, SlowStyle.DISPLAY, maxLines = 1)
                }
                SlowText(
                    text = "A quiet podcast tool. Sign in with your Pocket Casts account.",
                    style = SlowStyle.TITLE,
                    secondary = true,
                    modifier = Modifier.padding(top = 24.lp3Dp(), bottom = 40.lp3Dp()),
                )

                Field(
                    label = "Email",
                    value = state.email,
                    placeholder = "you@example.com",
                    onClick = {
                        navigateTo(
                            screenFactory = { TextEditScreen(it, EditRequest("Email", state.email)) },
                            resultCallback = { value -> viewModel.setEmail(value) },
                        )
                    },
                )
                Field(
                    label = "Password",
                    value = if (state.passwordShown) state.password else "•".repeat(state.password.length),
                    placeholder = "Password",
                    modifier = Modifier.padding(top = 28.lp3Dp()),
                    onClick = {
                        navigateTo(
                            screenFactory = { PasswordEditScreen(it, "Password", state.password) },
                            resultCallback = { value -> viewModel.setPassword(value) },
                        )
                    },
                    trailing = if (state.password.isEmpty()) {
                        null
                    } else {
                        Pair(if (state.passwordShown) "HIDE" else "SHOW", viewModel::togglePasswordShown)
                    },
                )

                state.error?.let { message ->
                    SlowText(message, SlowStyle.META, modifier = Modifier.padding(top = 24.lp3Dp()))
                }

                SignInButton(busy = state.busy, onClick = viewModel::signIn)
                SlowText(
                    text = NOT_AFFILIATED,
                    style = SlowStyle.META,
                    secondary = true,
                    align = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 24.lp3Dp()),
                )
            }
        }
    }
}

/**
 * A label over the value, ruled off underneath. The whole field opens the
 * editor; [trailing] is a word with its own tap, like SHOW.
 */
@Composable
private fun Field(
    label: String,
    value: String,
    placeholder: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: Pair<String, () -> Unit>? = null,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
        Column(
            Modifier
                .weight(1f)
                .lightClickable(onClickLabel = "Edit $label", onClick = onClick)
                .padding(vertical = 12.lp3Dp()),
        ) {
            SlowText(label, SlowStyle.META, secondary = true, maxLines = 1)
            SlowText(
                text = value.ifEmpty { placeholder },
                style = SlowStyle.MENU,
                secondary = value.isEmpty(),
                maxLines = 1,
                modifier = Modifier.padding(bottom = 12.lp3Dp()),
            )
        }
        trailing?.let { (word, onTap) ->
            Box(
                modifier = Modifier
                    .lightClickable(role = Role.Button, onClick = onTap)
                    .padding(start = 24.lp3Dp(), bottom = 24.lp3Dp(), top = 24.lp3Dp()),
            ) {
                SlowText(word, SlowStyle.ACTION, maxLines = 1)
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(6.lp3Dp()).background(LightThemeTokens.colors.content))
}

@Composable
private fun SignInButton(busy: Boolean, onClick: () -> Unit) {
    val colors = LightThemeTokens.colors
    val shape = RoundedCornerShape(72.lp3Dp())
    Box(
        modifier = Modifier
            .padding(top = 48.lp3Dp())
            .fillMaxWidth()
            .height(144.lp3Dp())
            .background(if (busy) colors.content else colors.background, shape)
            .border(6.lp3Dp(), colors.content, shape)
            .lightClickable(role = Role.Button, enabled = !busy, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SlowText(
            text = if (busy) "SIGNING IN…" else "SIGN IN",
            style = SlowStyle.PILL,
            color = if (busy) colors.background else colors.content,
            maxLines = 1,
        )
    }
}
