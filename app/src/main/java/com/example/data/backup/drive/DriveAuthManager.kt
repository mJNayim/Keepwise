package com.example.data.backup.drive

import android.accounts.Account
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.RemoteException
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed interface DriveAuthOutcome {
    data class TokenAcquired(
        val accessToken: String,
        val grantedScopes: List<String>
    ) : DriveAuthOutcome

    data class ResolutionRequired(
        val pendingIntent: PendingIntent? = null
    ) : DriveAuthOutcome

    data class Failed(
        val statusCode: Int? = null,
        val accountUnavailable: Boolean = false,
        val isTransientNetwork: Boolean = false,
        val detail: String
    ) : DriveAuthOutcome
}

interface DriveTokenGateway {
    suspend fun authorizeForeground(activity: Activity, hintedEmail: String?): DriveAuthOutcome
    fun extractResultFromIntent(context: Context, data: Intent?): DriveAuthOutcome
    suspend fun authorizeBackground(applicationContext: Context, hintedEmail: String?): DriveAuthOutcome
    suspend fun clearToken(context: Context, accessToken: String): Boolean
    suspend fun revokeDriveScope(context: Context, hintedEmail: String?): Boolean
}

class GmsDriveTokenGateway : DriveTokenGateway {

    override suspend fun authorizeForeground(
        activity: Activity,
        hintedEmail: String?
    ): DriveAuthOutcome {
        return executeAuthorize(
            context = activity,
            hintedEmail = hintedEmail,
            includePendingIntent = true
        )
    }

    override fun extractResultFromIntent(context: Context, data: Intent?): DriveAuthOutcome {
        if (data == null) {
            return DriveAuthOutcome.Failed(detail = "Authorization did not complete.")
        }
        return try {
            val result = Identity.getAuthorizationClient(context)
                .getAuthorizationResultFromIntent(data)
            tokenOutcomeFromResult(result)
        } catch (e: ApiException) {
            classifyApiException(e)
        } catch (t: Throwable) {
            classifyUnexpectedThrowable(t)
        }
    }

    override suspend fun authorizeBackground(
        applicationContext: Context,
        hintedEmail: String?
    ): DriveAuthOutcome {
        if (hintedEmail.isNullOrBlank()) {
            return DriveAuthOutcome.Failed(
                accountUnavailable = true,
                detail = "No Google account connected."
            )
        }
        return executeAuthorize(
            context = applicationContext,
            hintedEmail = hintedEmail,
            includePendingIntent = false
        )
    }

    override suspend fun clearToken(context: Context, accessToken: String): Boolean {
        return try {
            if (accessToken.isBlank()) return false
            val request = ClearTokenRequest.builder()
                .setToken(accessToken)
                .build()
            Identity.getAuthorizationClient(context).clearToken(request).awaitTask()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    override suspend fun revokeDriveScope(context: Context, hintedEmail: String?): Boolean {
        return try {
            val builder = RevokeAccessRequest.builder()
                .setScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            val cleanEmail = hintedEmail?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanEmail != null) {
                builder.setAccount(Account(cleanEmail, GOOGLE_ACCOUNT_TYPE))
            }
            Identity.getAuthorizationClient(context).revokeAccess(builder.build()).awaitTask()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun executeAuthorize(
        context: Context,
        hintedEmail: String?,
        includePendingIntent: Boolean
    ): DriveAuthOutcome {
        return try {
            val builder = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            val cleanEmail = hintedEmail?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanEmail != null) {
                builder.setAccount(Account(cleanEmail, GOOGLE_ACCOUNT_TYPE))
            }
            val result = Identity.getAuthorizationClient(context)
                .authorize(builder.build())
                .awaitTask()

            if (result.hasResolution()) {
                DriveAuthOutcome.ResolutionRequired(
                    pendingIntent = if (includePendingIntent) result.pendingIntent else null
                )
            } else {
                tokenOutcomeFromResult(result)
            }
        } catch (e: ApiException) {
            classifyApiException(e)
        } catch (t: Throwable) {
            classifyUnexpectedThrowable(t)
        }
    }

    private fun tokenOutcomeFromResult(result: AuthorizationResult): DriveAuthOutcome {
        val token = result.accessToken
        val grantedScopes = result.grantedScopes.map { it.trim() }.filter { it.isNotEmpty() }
        val hasDriveFile = grantedScopes.isEmpty() || grantedScopes.contains(DRIVE_FILE_SCOPE)
        if (!hasDriveFile) {
            return DriveAuthOutcome.Failed(
                detail = "Required Google Drive permission was not granted."
            )
        }
        return if (!token.isNullOrBlank()) {
            DriveAuthOutcome.TokenAcquired(
                accessToken = token,
                grantedScopes = grantedScopes
            )
        } else {
            DriveAuthOutcome.Failed(
                detail = "Google Drive sign-in returned an empty credential."
            )
        }
    }

    private fun classifyApiException(e: ApiException): DriveAuthOutcome {
        val code = e.statusCode
        val sanitized = DriveBackupLogSanitizer.sanitize(e.message)
        val isTransient = code == CommonStatusCodes.NETWORK_ERROR ||
            code == CommonStatusCodes.TIMEOUT ||
            code == CommonStatusCodes.INTERRUPTED ||
            code == CommonStatusCodes.INTERNAL_ERROR ||
            code == CommonStatusCodes.RECONNECTION_TIMED_OUT ||
            code == CommonStatusCodes.RECONNECTION_TIMED_OUT_DURING_UPDATE ||
            code == CommonStatusCodes.SERVICE_VERSION_UPDATE_REQUIRED ||
            code == CommonStatusCodes.API_NOT_CONNECTED ||
            code == CommonStatusCodes.CONNECTION_SUSPENDED_DURING_CALL

        val accountUnavailable = code == CommonStatusCodes.SIGN_IN_REQUIRED ||
            code == CommonStatusCodes.INVALID_ACCOUNT ||
            code == CommonStatusCodes.RESOLUTION_REQUIRED

        return DriveAuthOutcome.Failed(
            statusCode = code,
            accountUnavailable = accountUnavailable,
            isTransientNetwork = isTransient,
            detail = sanitized.ifEmpty { "Google account authorization failed (code=$code)." }
        )
    }

    private fun classifyUnexpectedThrowable(t: Throwable): DriveAuthOutcome {
        val isTransient = t is IOException || t is TimeoutException || t is RemoteException
        return DriveAuthOutcome.Failed(
            isTransientNetwork = isTransient,
            detail = DriveBackupLogSanitizer.sanitize(t.message)
                .ifEmpty { t::class.java.simpleName }
        )
    }

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        private const val GOOGLE_ACCOUNT_TYPE = "com.google"
    }
}

private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
    addOnSuccessListener { value ->
        if (cont.isActive) cont.resume(value)
    }
    addOnFailureListener { exc ->
        if (cont.isActive) cont.resumeWithException(exc)
    }
    addOnCanceledListener {
        if (cont.isActive) cont.cancel()
    }
}
