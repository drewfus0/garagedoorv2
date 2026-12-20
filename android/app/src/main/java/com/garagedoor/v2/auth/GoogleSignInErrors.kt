package com.garagedoor.v2.auth

import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.firebase.auth.FirebaseAuthException

/**
 * What the sign-in screen shows when "Continue with Google" fails. Credential Manager's own messages
 * ("No credentials available") don't say it was the Google sign-in that failed, or what to do.
 */
object GoogleSignInErrors {
    const val PREFIX = "Google sign-in failed"

    fun message(error: Throwable): String = when (error) {
        is GetCredentialCancellationException -> "Google sign-in was cancelled."
        is NoCredentialException ->
            "$PREFIX: no Google account is signed in on this device. Add one in Settings > Accounts, " +
                "or sign in with email instead."
        is GetCredentialException -> "$PREFIX: ${detail(error)}"
        is FirebaseAuthException -> "$PREFIX: the app couldn't sign you in with that Google account (${detail(error)})."
        else -> "$PREFIX: ${detail(error)}"
    }

    private fun detail(error: Throwable): String =
        error.localizedMessage?.trim()?.takeIf { it.isNotEmpty() } ?: error.javaClass.simpleName
}
