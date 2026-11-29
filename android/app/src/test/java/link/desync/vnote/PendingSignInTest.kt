package link.desync.vnote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import link.desync.vnote.auth.TokenStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

// Who gets to act on a code exchange's answer (#676): one activity instance,
// and nobody once the user signed out or a newer redirect took its place.
class PendingSignInTest {
    @Test
    fun anExchangesAnswerIsTakenOnce() {
        val pending = PendingSignIn(CoroutineScope(Dispatchers.Unconfined))
        val exchange = pending.redeem { Result.success(FIRST) }

        assertSame(exchange, pending.redeeming)
        assertEquals(FIRST, runBlocking { exchange.await() }.getOrNull())
        assertTrue("the instance that is alive takes it", pending.take(exchange))
        assertNull(pending.redeeming)
        assertFalse("and no other instance after it", pending.take(exchange))
    }

    @Test
    fun aSignOutWhileTheExchangeIsOutLeavesItsAnswerUntaken() {
        val pending = PendingSignIn(CoroutineScope(Dispatchers.Unconfined))
        val answer = CompletableDeferred<Result<TokenStore.Tokens>>()
        val exchange = pending.redeem { answer.await() }
        pending.unidentified = FIRST

        pending.drop()
        answer.complete(Result.success(SECOND))

        assertNull(pending.redeeming)
        assertNull(pending.unidentified)
        // The exchange itself finishes: the code is spent either way.
        assertEquals(SECOND, runBlocking { exchange.await() }.getOrNull())
        assertFalse("nobody acts on a sign-in the user signed out of", pending.take(exchange))
    }

    @Test
    fun aNewerRedirectTakesThePlaceOfAnExchangeStillOut() {
        val pending = PendingSignIn(CoroutineScope(Dispatchers.Unconfined))
        val firstAnswer = CompletableDeferred<Result<TokenStore.Tokens>>()
        val first = pending.redeem { firstAnswer.await() }
        val second = pending.redeem { Result.success(SECOND) }
        firstAnswer.complete(Result.success(FIRST))
        runBlocking { first.await() }

        assertFalse("the earlier exchange's tokens are not the sign-in", pending.take(first))
        assertSame("and taking it did not disturb the newer one", second, pending.redeeming)
        assertTrue(pending.take(second))
        assertEquals(SECOND, runBlocking { second.await() }.getOrNull())
    }

    private companion object {
        val FIRST = TokenStore.Tokens(accessToken = "first-access", refreshToken = "first-refresh", accessTokenExpiryEpochSeconds = null)
        val SECOND = TokenStore.Tokens(accessToken = "second-access", refreshToken = "second-refresh", accessTokenExpiryEpochSeconds = null)
    }
}
