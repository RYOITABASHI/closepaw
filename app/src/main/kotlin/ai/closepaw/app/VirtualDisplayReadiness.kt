package ai.closepaw.app

import ai.closepaw.platform.virtualdisplay.ShizukuClient
import ai.closepaw.platform.virtualdisplay.ShizukuHealGate
import ai.closepaw.platform.virtualdisplay.VirtualDisplayPlatform
import ai.closepaw.rpc.RpcStopAllSignal
import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

internal typealias ShizukuAdmission = ShizukuReadinessState.Token<IBinder>

internal object ShizukuReadiness {
    private const val TAG = "ShizukuReadiness"
    private const val PROBE_SIZE = 32
    private const val PROBE_DENSITY_DPI = 160

    private val state = ShizukuReadinessState<IBinder>()

    // Both probe entry points hold ShizukuHealGate. Keep the callback token until cleanup
    // succeeds, so a lost release response cannot accumulate probe displays.
    private data class ProbeDisplay(val client: ShizukuClient, val id: Int)
    private var pendingRelease: ProbeDisplay? = null

    fun advanceGeneration(generation: Long) = state.advanceGeneration(generation)

    /**
     * SDK callbacks carry no Binder argument. Treat them as signals to sample the current
     * slot, so a delayed callback never publishes its own receive/death result.
     */
    @Synchronized
    fun observeBinder(onGenerationChanged: () -> Unit): Boolean {
        val changed = state.observeBinder(currentBinder())
        if (changed) onGenerationChanged()
        return changed
    }

    fun assess(): ShizukuReadinessAssessment = state.assess(currentBinder())

    /**
     * Recheck current server authorization over the captured Binder from a worker thread.
     * SDK checkSelfPermission can return a previously cached grant.
     */
    fun verifyForAdmission(): ShizukuAdmission? {
        val token = state.token()
        val assessment = assess()
        if (!assessment.ready || !state.isCurrent(token, currentBinder())) return null
        val authorized = liveAuthorization(token.binder)
        if (authorized != true) {
            state.observe(token, assessment.inventory, authorized)
            return null
        }
        return token.takeIf(::canAdmit)
    }

    fun canAdmit(token: ShizukuAdmission?): Boolean {
        if (token == null) return false
        val binder = token.binder?.takeIf { it === Shizuku.getBinder() && it.isBinderAlive }
        return binder != null && state.permits(token, binder)
    }

    /**
     * The trusted draft receiver can run with MCP disabled. Observe the live binder there
     * without enabling the recovery writer or opening an MCP listener.
     */
    suspend fun refreshForStandaloneDraft(context: Context, withinDeadline: () -> Boolean): Boolean {
        fun allowed() = withinDeadline() && McpMaintenance.active == null &&
            !RpcStopAllSignal.isRaised() &&
            AgentService.instance?.isInternalIntakeBusy() == false &&
            !VirtualDisplayPlatform.anySessionActive() && !ShizukuHealGate.vdActivationInFlight &&
            !SelfRestartLatch.isEngaged(SystemClock.elapsedRealtime())
        if (!allowed() || !ShizukuHealGate.tryClaimHeal()) return false
        return try {
            observeBinder {}
            refresh(context, generation = { state.token().generation }, allowDisplayProbe = ::allowed) {
                val result = ShizukuClient().executeShellCommandCapturing(
                    arrayOf("sh", "-c", ShizukuInventory.PROBE_COMMAND), 1_000,
                )
                if (result.exitCode == 0 && !result.truncated) ShizukuInventory.parse(result.stdout)
                else ShizukuInventory.Unavailable
            }.ready
        } finally {
            ShizukuHealGate.releaseHeal()
        }
    }

    /** The caller holds the recovery gate for display probing and supplies a last-moment gate. */
    suspend fun refresh(
        context: Context,
        generation: () -> Long,
        allowDisplayProbe: () -> Boolean,
        inspect: suspend () -> ShizukuInventory,
    ): ShizukuReadinessAssessment = withContext(Dispatchers.IO) {
        val token = synchronized(this@ShizukuReadiness) {
            advanceGeneration(generation())
            state.token()
        }
        val inventory = inspect()
        fun isCurrent() = generation() == token.generation && state.isCurrent(token, currentBinder())
        if (!isCurrent()) return@withContext assess()
        val authorized = liveAuthorization(token.binder)
        if (!isCurrent() || !state.observe(token, inventory, authorized)) return@withContext assess()
        if (inventory is ShizukuInventory.One && authorized == true &&
            !assess().displayVerified && allowDisplayProbe() && isCurrent()
        ) {
            val verified = verifyDisplay(context) { isCurrent() && allowDisplayProbe() }
            if (isCurrent()) state.verifyDisplay(token, inventory, verified)
        }
        assess()
    }

    private fun currentBinder(): IBinder? = try {
        Shizuku.getBinder()?.takeIf { it.pingBinder() }
    } catch (_: Exception) {
        null
    }

    private fun liveAuthorization(binder: IBinder?): Boolean? = try {
        binder?.let { IShizukuService.Stub.asInterface(it).checkSelfPermission() }
    } catch (_: Exception) {
        null
    }

    /** Exercise the same required display flags and surface transport used by a session. */
    private fun verifyDisplay(context: Context, canCreate: () -> Boolean): Boolean {
        val client = ShizukuClient()
        return try {
            val displays = context.getSystemService(DisplayManager::class.java) ?: return false
            pendingRelease?.let { pending ->
                if (!canCreate()) return false
                if (displays.getDisplay(pending.id) != null) {
                    pending.client.releaseVirtualDisplayVerified(pending.id)
                    if (displays.getDisplay(pending.id) != null) return false
                }
                pendingRelease = null
            }
            client.bypassHiddenApis()
            ImageReader.newInstance(PROBE_SIZE, PROBE_SIZE, PixelFormat.RGBA_8888, 2).use { reader ->
                ImageReader.newInstance(PROBE_SIZE, PROBE_SIZE, PixelFormat.RGBA_8888, 2).use { replacement ->
                    if (!canCreate()) return false
                    val id = client.createVirtualDisplay(
                        name = "closepaw_readiness",
                        width = PROBE_SIZE,
                        height = PROBE_SIZE,
                        densityDpi = PROBE_DENSITY_DPI,
                        surface = reader.surface,
                        flags = VirtualDisplayPlatform.DISPLAY_FLAGS,
                    )
                    if (id <= 0) return false
                    pendingRelease = ProbeDisplay(client, id)
                    val used: Boolean
                    val released: Boolean
                    try {
                        used = displays.getDisplay(id)?.isValid == true &&
                            client.setVirtualDisplaySurface(id, replacement.surface)
                    } finally {
                        released = client.releaseVirtualDisplayVerified(id)
                    }
                    val absent = displays.getDisplay(id) == null
                    if (absent) pendingRelease = null
                    used && released && absent
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "VD verification failed: ${e.javaClass.simpleName}")
            false
        }
    }
}

internal fun probeVirtualDisplayReady(): Boolean = ShizukuReadiness.verifyForAdmission() != null
