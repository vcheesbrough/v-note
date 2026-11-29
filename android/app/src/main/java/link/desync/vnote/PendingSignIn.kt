package link.desync.vnote

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import link.desync.vnote.auth.TokenStore

// A sign-in that is under way (#676), from the redirect to the identity
// decision. Held here so it outlives an activity instance: a rotation, a
// dark-mode switch or a resize recreates [MainActivity], and the instance
// that follows carries on with what this holds instead of sending the user
// back through the browser. It goes when the activity is finished for good.
//
// It is still outside [TokenStore] (#671): nothing that syncs reads this, so
// a sign-in's token reaches nothing but `/me` until the activity has decided
// what the sign-in does to this install. Used on the main thread only.
internal class PendingSignIn : ViewModel {
    constructor() : super()

    // On [scope] instead of the main thread, which a unit test does not have.
    constructor(scope: CoroutineScope) : super(scope)

    // The authorization code being exchanged for tokens, until an activity
    // instance has taken the answer. On this holder's scope, so a recreated
    // activity waits for the same exchange: a code can be spent once.
    var redeeming: Deferred<Result<TokenStore.Tokens>>? = null
        private set

    // A completed sign-in whose tokens are not stored yet: `/me` has not said
    // whose they are. Kept so it can be asked again, by Retry or by the next
    // activity instance.
    var unidentified: TokenStore.Tokens? = null

    // A sign-in as a different identity, waiting on the user because this
    // device still holds another account's unsynced changes (#159).
    var identitySwitch by mutableStateOf<IdentitySwitch?>(null)

    // Starts [exchange], in place of any exchange still out: the newest
    // redirect is the sign-in.
    fun redeem(exchange: suspend () -> Result<TokenStore.Tokens>): Deferred<Result<TokenStore.Tokens>> =
        viewModelScope.async { exchange() }.also { redeeming = it }

    // Takes [exchange]'s answer: true for the one instance that is to act on
    // it. False when the user signed out, or another redirect arrived, while
    // it was out.
    fun take(exchange: Deferred<Result<TokenStore.Tokens>>): Boolean {
        if (redeeming !== exchange) return false
        redeeming = null
        return true
    }

    // Sign-out: whatever was under way is forgotten. An exchange still out
    // finishes with nobody to take its answer.
    fun drop() {
        redeeming = null
        unidentified = null
    }
}
