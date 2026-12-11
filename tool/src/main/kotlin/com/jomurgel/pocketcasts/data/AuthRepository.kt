package com.jomurgel.pocketcasts.data

import com.jomurgel.pocketcasts.data.api.AuthApi
import com.jomurgel.pocketcasts.data.api.AuthError
import com.jomurgel.pocketcasts.data.api.AuthSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

sealed interface AuthState {
    /** Persisted tokens not yet loaded. */
    data object Unknown : AuthState
    data object SignedOut : AuthState
    data class SignedIn(val email: String) : AuthState
}

sealed interface SignInResult {
    data object Success : SignInResult
    data class Failure(val error: AuthError) : SignInResult
}

class AuthRepository(
    private val tokenStore: TokenStore,
    private val authApi: AuthApi,
    val session: AuthSession,
    /** Wipes everything cached for the account: library, outboxes, queue, downloads. */
    private val clearAccountData: suspend () -> Unit = {},
) {
    private val _authState = MutableStateFlow<AuthState>(AuthState.Unknown)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    /** Load persisted tokens into state; safe to call repeatedly. */
    suspend fun restore() {
        if (_authState.value != AuthState.Unknown) return
        val tokens = tokenStore.read()
        _authState.value = if (tokens == null) {
            AuthState.SignedOut
        } else {
            AuthState.SignedIn(tokens.email)
        }
    }

    suspend fun signIn(email: String, password: String): SignInResult {
        return try {
            val response = authApi.login(email, password)
            val signedInEmail = response.email.ifBlank { email }
            // A session can expire with unsynced changes still queued. They may
            // only ever be pushed to the account that made them.
            val cached = tokenStore.cachedAccount()
            if (cached != null && cached != accountIdentity(response.uuid, signedInEmail)) {
                clearAccountData()
            }
            tokenStore.write(
                AuthTokens(
                    accessToken = response.accessToken,
                    refreshToken = response.refreshToken,
                    email = signedInEmail,
                    accountUuid = response.uuid,
                ),
            )
            _authState.value = AuthState.SignedIn(signedInEmail)
            SignInResult.Success
        } catch (error: AuthError) {
            SignInResult.Failure(error)
        }
    }

    /**
     * Deliberate sign-out: nothing of the account stays on the device. Once
     * begun it runs to the end even if whoever asked is gone, because half a
     * wipe is worse than none.
     */
    suspend fun signOut() {
        withContext(NonCancellable) {
            tokenStore.clear()
            _authState.value = AuthState.SignedOut
            clearAccountData()
        }
    }

    /**
     * Called by the session when a token refresh fails permanently. The user
     * didn't ask to leave, so downloads and unsynced changes are kept for when
     * they sign back in.
     */
    suspend fun onSessionExpired() {
        tokenStore.expire()
        _authState.value = AuthState.SignedOut
    }
}

/**
 * Runs every step, in order, even when one fails, then rethrows the first
 * failure. A wipe that stopped at its first hiccup would leave the rest of the
 * account behind while the screen says signed out.
 */
internal suspend fun runEvery(vararg steps: suspend () -> Unit) {
    var first: Throwable? = null
    for (step in steps) {
        try {
            step()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (first == null) first = failure
        }
    }
    first?.let { throw it }
}
