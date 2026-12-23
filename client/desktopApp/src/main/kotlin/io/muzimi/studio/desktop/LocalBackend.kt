package io.muzimi.studio.desktop

import java.awt.EventQueue
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

internal const val ENDPOINT = "127.0.0.1:8000"
private const val LAUNCHER = "client/desktopApp/resident_backend.py"

internal fun isBackendProject(root: Path): Boolean = listOf(
    "pyproject.toml", "server/app.py", "server/config.py", ".venv/Scripts/python.exe", LAUNCHER,
).all { Files.isRegularFile(root.resolve(it)) }

internal fun backendCommand(root: Path) = listOf(
    "uv.exe", "run", "--offline", "--no-config", "--no-env-file", "--no-python-downloads",
    "--no-sync", "--python", "3.11", "python", "-I", "-B", root.resolve(LAUNCHER).toString(),
)

internal enum class BackendState(val label: String) {
    IDLE("未托管"), STARTING("正在启动"), RUNNING("运行中"), STOPPING("等待停止"),
    FAILED("启动失败或意外退出"),
}

internal fun interface OwnedBackend {
    fun stop()
}

// All state transitions, including callbacks from the worker, are serialized on the AWT event thread.
internal class LocalBackend(
    private val launch: (Path, () -> Unit, (Int) -> Unit) -> OwnedBackend = ::startWorker,
    private val changed: (BackendState, String?) -> Unit,
) {
    private var owned: OwnedBackend? = null
    var state = BackendState.IDLE
        private set
    val canStart get() = owned == null
    val canStop get() = owned != null && state != BackendState.STOPPING

    fun start(root: Path) {
        if (!canStart) return
        owned = launch(root, {
            if (state == BackendState.STARTING) transition(BackendState.RUNNING)
        }, ::finished)
        transition(BackendState.STARTING)
    }

    fun stop() {
        if (!canStop) return
        transition(BackendState.STOPPING)
        owned?.stop()
    }

    private fun finished(exit: Int) {
        owned = null
        if (state == BackendState.STOPPING) {
            transition(BackendState.IDLE)
            return
        }
        val reason = when (exit) {
            20 -> "需要本项目的 .venv 和 Python 3.11。"
            21 -> "后端安全检查失败。请预先配置进程级 Bearer 鉴权；托管入口不加载 .env。"
            22 -> "$ENDPOINT 不可用。未接管或停止其他进程。"
            else -> "后端未能启动或意外退出。请检查 uv、项目依赖和后端配置。"
        }
        transition(BackendState.FAILED, reason)
    }

    private fun transition(next: BackendState, reason: String? = null) {
        state = next
        changed(next, reason)
    }
}

// Only this process's private pipe can start/stop its server. Never kill by PID, port or name.
private class ControlPipe : OwnedBackend {
    private var input: OutputStream? = null
    private var stopped = false

    @Synchronized
    fun attach(stream: OutputStream) {
        input = stream
        if (stopped) stream.close() else {
            stream.write('S'.code)
            stream.flush()
        }
    }

    @Synchronized
    override fun stop() {
        stopped = true
        runCatching { input?.close() }
    }
}

private fun startWorker(root: Path, ready: () -> Unit, finished: (Int) -> Unit): OwnedBackend {
    val pipe = ControlPipe()
    thread(name = "studio-local-backend", isDaemon = true) {
        val exit = runCatching {
            val process = ProcessBuilder(backendCommand(root))
                .directory(root.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            try {
                pipe.attach(process.outputStream)
                val marker = "MUZIMI_READY\n".toByteArray()
                if (process.inputStream.readNBytes(marker.size).contentEquals(marker)) {
                    EventQueue.invokeLater { ready() }
                } else {
                    pipe.stop()
                }
            } catch (_: java.io.IOException) {
                pipe.stop()
            }
            process.waitFor()
        }.getOrDefault(-1)
        pipe.stop()
        EventQueue.invokeLater { finished(exit) }
    }
    return pipe
}
