@file:Suppress("DEPRECATION")

package com.example.accellogger

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope

// Keep legacy sign-in isolated to preserve the existing Drive and Gmail OAuth flow.
internal class GoogleAccountSignInHelper(context: Context) {

    private val client: GoogleSignInClient = GoogleSignIn.getClient(
        context,
        GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(
                Scope(DriveSyncConstants.DRIVE_SCOPE_URL),
                Scope(DriveSyncConstants.GMAIL_SEND_SCOPE_URL),
            )
            .build(),
    )

    val signInIntent: Intent
        get() = client.signInIntent

    fun signOut() {
        client.signOut()
    }

    fun signOut(onComplete: () -> Unit) {
        client.signOut().addOnCompleteListener { onComplete() }
    }

    fun getSignedInAccountFromIntent(data: Intent?) =
        GoogleSignIn.getSignedInAccountFromIntent(data)
}