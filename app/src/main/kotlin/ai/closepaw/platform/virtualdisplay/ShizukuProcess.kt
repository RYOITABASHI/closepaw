package ai.closepaw.platform.virtualdisplay

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java.io.InputStream
import java.io.OutputStream
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * A shell-uid process started through the Shizuku service.
 *
 * Deliberately not `Shizuku.newProcess`: the library's ShizukuRemoteProcess puts every instance
 * in a static set and links a death recipient that is only dropped when the Shizuku server dies.
 * With a dozen commands a minute that kept every finished command (and its unclosed stdout pipe)
 * for the life of the app, until the process ran out of file descriptors (field case 2026-12-25,
 * 40 h after start). Nothing outlives its caller here.
 *
 * A stream is fetched when first asked for, and whoever asks for it closes it.
 */
internal class ShizukuProcess(private val remote: IRemoteProcess) : Process() {
    private val stdin by lazy {
        ParcelFileDescriptor.AutoCloseOutputStream(call { remote.outputStream })
    }
    private val stdout by lazy {
        ParcelFileDescriptor.AutoCloseInputStream(call { remote.inputStream })
    }
    private val stderr by lazy {
        ParcelFileDescriptor.AutoCloseInputStream(call { remote.errorStream })
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = stderr
    override fun waitFor(): Int = call { remote.waitFor() }

    /** The server reports "still running" as IllegalArgumentException; [Process] promises this type. */
    override fun exitValue(): Int = try {
        call { remote.exitValue() }
    } catch (e: IllegalArgumentException) {
        if (e.message?.contains("process hasn't exited") != true) throw e
        throw IllegalThreadStateException(e.message)
    }

    override fun destroy() = call { remote.destroy() }

    private inline fun <T> call(block: () -> T): T = try {
        block()
    } catch (e: RemoteException) {
        throw RuntimeException(e)
    }

    companion object {
        /** Throws when Shizuku is not connected or refuses. */
        fun start(command: Array<String>): Process {
            val binder = checkNotNull(Shizuku.getBinder()) { "Shizuku binder is not available" }
            return start(IShizukuService.Stub.asInterface(binder), command)
        }

        internal fun start(service: IShizukuService, command: Array<String>): Process = try {
            ShizukuProcess(service.newProcess(command, null, null))
        } catch (e: RemoteException) {
            throw RuntimeException(e)
        }
    }
}
