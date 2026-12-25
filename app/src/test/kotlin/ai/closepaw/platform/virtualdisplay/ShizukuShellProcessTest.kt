package ai.closepaw.platform.virtualdisplay

import android.os.DeadObjectException
import com.google.common.truth.Truth.assertThat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import org.junit.Assert.assertThrows
import org.junit.Test

/** Finished shell commands must not keep file descriptors or library-side references. */
class ShizukuShellProcessTest {
    private val open = AtomicInteger()

    private inner class CountedStream(text: String) : ByteArrayInputStream(text.toByteArray()) {
        private var closed = false
        init { open.incrementAndGet() }
        override fun close() {
            if (!closed) open.decrementAndGet()
            closed = true
        }
    }

    private inner class FakeProcess(out: String, private val exit: Int) : Process() {
        private val stdout = CountedStream(out)
        private val stderr = CountedStream("warning")
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stdout
        override fun getErrorStream(): InputStream = stderr
        override fun waitFor() = exit
        override fun exitValue() = exit
        override fun destroy() = Unit
    }

    @Test
    fun `capturing many commands leaves no stream open`() {
        repeat(200) {
            val result = ShizukuShellExecutor().capture(FakeProcess("line $it", 0), "sh", 1_000)
            assertThat(result).isEqualTo(ShizukuShellResult("line $it", 0))
        }
        assertThat(open.get()).isEqualTo(0)
    }

    @Test
    fun `streams are closed when the command fails or is truncated`() {
        assertThat(ShizukuShellExecutor().capture(FakeProcess("no", 7), "sh", 1_000).exitCode).isEqualTo(7)
        assertThat(ShizukuShellExecutor().capture(FakeProcess("long output", 0), "sh", 1_000, 4))
            .isEqualTo(ShizukuShellResult("long", 0, truncated = true))
        assertThat(open.get()).isEqualTo(0)
    }

    private inline fun <reified T> fake(handler: InvocationHandler): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java), handler) as T

    @Test
    fun `a process is started on the service and reports its exit code`() {
        var running = true
        val remote = fake<IRemoteProcess> { _, method, _ ->
            check(method.name == "exitValue") { method.name }
            if (running) throw IllegalArgumentException("process hasn't exited") else 3
        }
        var started: List<String>? = null
        val service = fake<IShizukuService> { _, method, args ->
            check(method.name == "newProcess") { method.name }
            @Suppress("UNCHECKED_CAST")
            started = (args[0] as Array<String>).toList()
            remote
        }

        val process = ShizukuProcess.start(service, arrayOf("sh", "-c", "id"))

        assertThat(started).containsExactly("sh", "-c", "id").inOrder()
        assertThrows(IllegalThreadStateException::class.java) { process.exitValue() }
        running = false
        assertThat(process.exitValue()).isEqualTo(3)
    }

    @Test
    fun `a dead Shizuku server surfaces as a runtime exception`() {
        val service = fake<IShizukuService> { _, _, _ -> throw DeadObjectException() }
        assertThrows(RuntimeException::class.java) { ShizukuProcess.start(service, arrayOf("id")) }
    }

    /** Shizuku.newProcess retains every process it returns; see [ShizukuProcess]. */
    @Test
    fun `no source starts processes through the retaining library call`() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val offenders = root.walk().filter { it.extension == "kt" }.filter { file ->
            val text = file.readText()
            "\"newProcess\"" in text || Regex("""(?m)^(?!\s*(\*|//)).*\bShizuku\.newProcess\(""").containsMatchIn(text)
        }
        assertThat(offenders.map { it.name }.toList()).isEmpty()
    }
}
