package link.desync.sovereignnotes.auth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class TokenStore(
    context: Context,
) {
    private val prefs =
        EncryptedSharedPreferences.create(
            context,
            PREFS_NAME,
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )

    @Synchronized
    fun saveTokens(
        accessToken: String,
        refreshToken: String?,
        accessTokenExpiryEpochSeconds: Long?,
    ) {
        prefs
            .edit()
            .putString(KEY_ACCESS_TOKEN, accessToken)
            .putString(KEY_REFRESH_TOKEN, refreshToken)
            .putLong(
                KEY_ACCESS_EXPIRY,
                accessTokenExpiryEpochSeconds ?: 0L,
            ).apply()
    }

    @Synchronized
    fun save(tokens: Tokens) = saveTokens(tokens.accessToken, tokens.refreshToken, tokens.accessTokenExpiryEpochSeconds)

    // What a refresh made with [refreshToken] came to, applied only while
    // the store still holds that refresh token (#671). A refresh is a round
    // trip, and a sign-in — possibly as someone else — may have been stored
    // while it was out: its answer is then about tokens that are no longer
    // here, and must neither replace nor clear the ones that are. False when
    // it was dropped. [tokens] null is the provider refusing the grant.
    @Synchronized
    fun settleRefresh(
        refreshToken: String,
        tokens: Tokens?,
    ): Boolean {
        if (refreshToken() != refreshToken) return false
        // A provider that does not rotate the refresh token sends none.
        if (tokens == null) clear() else save(tokens.copy(refreshToken = tokens.refreshToken ?: refreshToken))
        return true
    }

    fun accessToken(): String? = prefs.getString(KEY_ACCESS_TOKEN, null)

    fun refreshToken(): String? = prefs.getString(KEY_REFRESH_TOKEN, null)

    fun accessTokenExpiryEpochSeconds(): Long? {
        val value = prefs.getLong(KEY_ACCESS_EXPIRY, 0L)
        return if (value > 0L) value else null
    }

    @Synchronized
    fun clear() {
        prefs.edit().clear().apply()
    }

    fun hasSession(): Boolean = !accessToken().isNullOrBlank()

    // What a token request was given. A sign-in's are held outside the store
    // until it is known whose they are (#671).
    data class Tokens(
        val accessToken: String,
        val refreshToken: String?,
        val accessTokenExpiryEpochSeconds: Long?,
    )

    companion object {
        private const val PREFS_NAME = "sovereign_notes_auth_tokens"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_ACCESS_EXPIRY = "access_token_expiry"
    }
}
