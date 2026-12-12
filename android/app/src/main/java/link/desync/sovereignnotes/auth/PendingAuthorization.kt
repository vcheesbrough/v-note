package link.desync.sovereignnotes.auth

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import net.openid.appauth.AuthorizationRequest

// The authorization request a sign-in sent to the browser, until it is
// answered (#678). A redirect is only a sign-in if it answers this: the
// activity it is delivered to is exported, so the redirect's own word for
// which request it answers, and for where its code is to be exchanged, is
// anybody's.
//
// On disk, not in memory: the process may die while the browser is up, and
// the redirect then starts a new one. Encrypted like the tokens, because it
// holds the PKCE verifier the code is exchanged with. One request at a time:
// starting another forgets the one before, and an answer spends it.
class PendingAuthorization(
    context: Context,
) {
    // Opened on first use: only a sign-in reads it.
    private val prefs: SharedPreferences by lazy {
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    @Synchronized
    fun start(request: AuthorizationRequest) {
        prefs.edit { putString(KEY_REQUEST, request.jsonSerializeString()) }
    }

    // The request out with the browser, if any. One that cannot be read
    // back is no request.
    @Synchronized
    fun current(): AuthorizationRequest? =
        prefs.getString(KEY_REQUEST, null)?.let { stored ->
            runCatching { AuthorizationRequest.jsonDeserialize(stored) }.getOrNull()
        }

    // The request [state] answers, spent: it is handed out once, so a
    // redirect delivered again answers nothing. Null, and nothing spent,
    // when [state] is not the pending request's.
    @Synchronized
    fun answeredBy(state: String?): AuthorizationRequest? {
        val request = current() ?: return null
        if (state == null || request.state != state) return null
        clear()
        return request
    }

    // True when there was a request to forget.
    @Synchronized
    fun clear(): Boolean {
        val pending = prefs.contains(KEY_REQUEST)
        prefs.edit { remove(KEY_REQUEST) }
        return pending
    }

    private companion object {
        const val PREFS_NAME = "sovereign_notes_pending_authorization"
        const val KEY_REQUEST = "request"
    }
}
