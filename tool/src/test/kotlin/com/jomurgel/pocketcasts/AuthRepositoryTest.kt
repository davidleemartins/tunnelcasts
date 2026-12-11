package com.jomurgel.pocketcasts

import com.jomurgel.pocketcasts.data.AuthRepository
import com.jomurgel.pocketcasts.data.AuthState
import com.jomurgel.pocketcasts.data.SignInResult
import com.jomurgel.pocketcasts.data.runEvery
import com.jomurgel.pocketcasts.data.api.AuthApi
import com.jomurgel.pocketcasts.data.api.AuthError
import com.jomurgel.pocketcasts.data.api.AuthSession
import com.jomurgel.pocketcasts.data.api.LoginTokenResponseDto
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class LoginScriptApi(
    private val onLogin: suspend (String, String) -> LoginTokenResponseDto,
) : AuthApi {
    override suspend fun login(email: String, password: String): LoginTokenResponseDto =
        onLogin(email, password)

    override suspend fun refresh(refreshToken: String): LoginTokenResponseDto =
        error("not under test")
}

private fun repo(store: FakeTokenStore, api: AuthApi, onClear: suspend () -> Unit = {}): AuthRepository =
    AuthRepository(store, api, AuthSession(store, api), onClear)

private fun loginAs(uuid: String, email: String) = LoginScriptApi { _, _ ->
    LoginTokenResponseDto(email = email, uuid = uuid, accessToken = "access-$uuid", refreshToken = "refresh-$uuid")
}

class AuthRepositoryTest {

    @Test
    fun `restore with no tokens is signed out`() = runTest {
        val repository = repo(FakeTokenStore(), LoginScriptApi { _, _ -> error("no") })
        repository.restore()
        assertEquals(AuthState.SignedOut, repository.authState.value)
    }

    @Test
    fun `sign in persists tokens and updates state`() = runTest {
        val store = FakeTokenStore()
        val api = LoginScriptApi { _, _ ->
            LoginTokenResponseDto(
                email = "jo@example.com",
                uuid = "user-uuid-1",
                accessToken = "access-1",
                refreshToken = "refresh-1",
            )
        }
        val repository = repo(store, api)

        val result = repository.signIn("jo@example.com", "hunter2")

        assertIs<SignInResult.Success>(result)
        assertEquals("access-1", store.tokens?.accessToken)
        assertEquals(AuthState.SignedIn("jo@example.com"), repository.authState.value)
    }

    @Test
    fun `failed sign in leaves signed out state and no tokens`() = runTest {
        val store = FakeTokenStore()
        val repository = repo(store, LoginScriptApi { _, _ -> throw AuthError.InvalidCredentials() })

        repository.restore()
        val result = repository.signIn("jo@example.com", "wrong")

        assertIs<SignInResult.Failure>(result)
        assertIs<AuthError.InvalidCredentials>(result.error)
        assertNull(store.tokens)
        assertEquals(AuthState.SignedOut, repository.authState.value)
    }

    @Test
    fun `sign out clears tokens`() = runTest {
        val store = FakeTokenStore()
        val api = LoginScriptApi { _, _ ->
            LoginTokenResponseDto(accessToken = "access-1", refreshToken = "refresh-1")
        }
        val repository = repo(store, api)
        repository.signIn("jo@example.com", "hunter2")

        repository.signOut()

        assertNull(store.tokens)
        assertEquals(AuthState.SignedOut, repository.authState.value)
    }

    @Test
    fun `sign out wipes cached account data`() = runTest {
        var clears = 0
        val store = FakeTokenStore()
        val repository = repo(store, loginAs("u1", "a@example.com")) { clears++ }
        repository.signIn("a@example.com", "pw")

        repository.signOut()

        assertEquals(1, clears)
        assertNull(store.cachedAccount())
    }

    @Test
    fun `a sign out that has started finishes even if the screen that asked goes away`() = runTest {
        var cleared = false
        val store = FakeTokenStore()
        val repository = repo(store, loginAs("u1", "a@example.com")) {
            delay(100)
            cleared = true
        }
        repository.signIn("a@example.com", "pw")

        val asking = launch { repository.signOut() }
        runCurrent()
        asking.cancel()
        advanceUntilIdle()

        assertTrue(cleared)
        assertNull(store.tokens)
        assertEquals(AuthState.SignedOut, repository.authState.value)
    }

    @Test
    fun `expired session keeps cached data for the same account`() = runTest {
        var clears = 0
        val store = FakeTokenStore()
        val repository = repo(store, loginAs("u1", "a@example.com")) { clears++ }
        repository.signIn("a@example.com", "pw")

        repository.onSessionExpired()
        assertNull(store.tokens)
        assertEquals(AuthState.SignedOut, repository.authState.value)
        repository.signIn("a@example.com", "pw")

        assertEquals(0, clears)
    }

    @Test
    fun `signing in as another account after expiry wipes the previous data first`() = runTest {
        var clears = 0
        val store = FakeTokenStore()
        repo(store, loginAs("u1", "a@example.com")) { clears++ }.apply {
            signIn("a@example.com", "pw")
            onSessionExpired()
        }

        repo(store, loginAs("u2", "b@example.com")) { clears++ }.signIn("b@example.com", "pw")

        assertEquals(1, clears)
        assertEquals("u2", store.cachedAccount())
    }

    @Test
    fun `a wipe keeps going past a step that fails, then reports it`() = runTest {
        val ran = mutableListOf<Int>()
        val failure = runCatching {
            runEvery(
                { ran += 1 },
                { ran += 2; error("disk full") },
                { ran += 3 },
            )
        }.exceptionOrNull()

        assertEquals(listOf(1, 2, 3), ran)
        assertEquals("disk full", failure?.message)
    }
}
