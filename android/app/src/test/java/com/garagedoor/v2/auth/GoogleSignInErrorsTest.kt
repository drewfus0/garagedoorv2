package com.garagedoor.v2.auth

import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.NoCredentialException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleSignInErrorsTest {
    @Test
    fun noGoogleAccountSaysGoogleSignInFailedAndWhatToDo() {
        val msg = GoogleSignInErrors.message(NoCredentialException("No credentials available"))
        assertTrue(msg, msg.startsWith("Google sign-in failed"))
        assertTrue(msg, msg.contains("no Google account"))
        assertTrue(msg, msg.contains("email"))
    }

    @Test
    fun cancellationIsNotReportedAsAFailure() {
        assertEquals("Google sign-in was cancelled.", GoogleSignInErrors.message(GetCredentialCancellationException("x")))
    }

    @Test
    fun otherErrorsKeepTheirDetailBehindTheGooglePrefix() {
        assertEquals(
            "Google sign-in failed: boom",
            GoogleSignInErrors.message(GetCredentialUnknownException("boom"))
        )
        assertEquals("Google sign-in failed: IllegalStateException", GoogleSignInErrors.message(IllegalStateException()))
    }
}
