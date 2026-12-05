package ai.closepaw.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualDisplayReadinessTest {
    private val oldBinder = Any()
    private val newBinder = Any()
    private val liveServer = ShizukuInventory.One(ShizukuServerIdentity.Present(42, 100))

    @Test
    fun staleBinderCallbackCannotPublishAReadyReplacement() {
        val state = ShizukuReadinessState<Any>()
        state.advanceGeneration(1)
        state.observeBinder(oldBinder)
        val first = state.token()

        state.observeBinder(newBinder)
        val second = state.token()
        assertFalse(state.observe(first, liveServer, authorized = true))
        assertFalse(state.verifyDisplay(first, liveServer, verified = true))
        assertTrue(state.observe(second, liveServer, authorized = true))
        assertFalse(state.assess(newBinder).ready)
        assertTrue(state.verifyDisplay(second, liveServer, verified = true))
        assertTrue(state.assess(newBinder).ready)
    }

    @Test
    fun unavailableInventoryCannotAdmitEvenWithLiveAuthorizedBinder() {
        val state = ShizukuReadinessState<Any>()
        state.observeBinder(newBinder)
        val token = state.token()
        assertTrue(state.observe(token, liveServer, authorized = true))
        assertTrue(state.verifyDisplay(token, liveServer, verified = true))
        assertTrue(state.assess(newBinder).ready)

        assertTrue(state.observe(token, ShizukuInventory.Unavailable, authorized = true))
        assertFalse(state.assess(newBinder).ready)
        assertFalse(state.verifyDisplay(token, liveServer, verified = true))
    }

    @Test
    fun writeGenerationChangeAndBinderDeathInvalidateVerification() {
        val state = ShizukuReadinessState<Any>()
        state.observeBinder(newBinder)
        val token = state.token()
        assertTrue(state.observe(token, liveServer, authorized = true))
        assertTrue(state.verifyDisplay(token, liveServer, verified = true))
        assertFalse(state.assess(null).ready)

        state.advanceGeneration(1)
        assertFalse(state.verifyDisplay(token, liveServer, verified = true))
        assertFalse(state.assess(newBinder).ready)
    }

    @Test
    fun authorizationLossRevokesVerification() {
        val state = ShizukuReadinessState<Any>()
        state.observeBinder(newBinder)
        val token = state.token()
        assertTrue(state.observe(token, liveServer, authorized = true))
        assertTrue(state.verifyDisplay(token, liveServer, verified = true))
        assertTrue(state.observe(token, liveServer, authorized = false))
        assertFalse(state.assess(newBinder).ready)
        assertTrue(state.observe(token, liveServer, authorized = true))
        assertFalse(state.assess(newBinder).ready)
    }
}
