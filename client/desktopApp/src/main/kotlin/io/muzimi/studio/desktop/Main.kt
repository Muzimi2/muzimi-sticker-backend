package io.muzimi.studio.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.muzimi.studio.shared.StudioPlatform
import io.muzimi.studio.shared.ui.StudioApp
import java.awt.EventQueue
import java.awt.Frame
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File
import javax.swing.JFileChooser
import javax.swing.JOptionPane

internal const val TITLE = "Muzimi2 Studio"

fun main() = application {
    val windowState = rememberWindowState(width = 1120.dp, height = 760.dp)
    val controls = remember { DesktopControls { exitApplication() } }
    LaunchedEffect(windowState.isMinimized) {
        if (windowState.isMinimized && controls.minimizeToTray) controls.hide()
    }
    Window(
        onCloseRequest = controls::closeWindow,
        visible = controls.visible,
        title = TITLE,
        state = windowState,
        onPreviewKeyEvent = { event ->
            if (event.type == KeyEventType.KeyDown && event.isCtrlPressed && event.key == Key.V) {
                pasteClipboardIntoIntake()
            } else {
                false
            }
        },
    ) {
        DisposableEffect(window) {
            controls.attach(window) { windowState.isMinimized = false }
            val dropTarget = DropTarget(
                window,
                DnDConstants.ACTION_COPY,
                object : DropTargetAdapter() {
                    override fun drop(event: DropTargetDropEvent) {
                        event.acceptDrop(DnDConstants.ACTION_COPY)
                        val files = runCatching {
                            event.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>
                        }.getOrNull().orEmpty()
                        submitFiles(files)
                        event.dropComplete(files.isNotEmpty())
                    }
                },
                true,
            )
            onDispose {
                runCatching { (window as java.awt.Component).dropTarget = null }
                controls.dispose()
            }
        }
        MenuBar {
            Menu("素材") {
                Item("粘贴剪贴板素材", onClick = { pasteClipboardIntoIntake() })
                Item("导入文件…", onClick = controls::pickFiles)
            }
            Menu("桌面") {
                Item("隐藏到托盘", enabled = controls.trayAvailable, onClick = controls::hide)
                CheckboxItem("关闭时隐藏到托盘", checked = controls.closeToTray, enabled = controls.trayAvailable) {
                    controls.closeToTray = it
                }
                CheckboxItem("最小化时隐藏到托盘", checked = controls.minimizeToTray, enabled = controls.trayAvailable) {
                    controls.minimizeToTray = it
                }
                Separator()
                Item("本机后端 · ${controls.status.label}", enabled = false, onClick = {})
                Item("启动本机后端…", enabled = controls.canStart, onClick = controls::start)
                Item("停止本次后端…", enabled = controls.canStop, onClick = controls::stop)
                Separator()
                Item("退出 $TITLE", onClick = controls::exit)
            }
        }
        StudioApp(platform = StudioPlatform.Desktop)
    }
}

private class DesktopControls(private val exitApplication: () -> Unit) {
    var visible by mutableStateOf(true)
        private set
    var closeToTray by mutableStateOf(true)
    var minimizeToTray by mutableStateOf(true)
    var status by mutableStateOf(BackendState.IDLE)
        private set
    private var tray by mutableStateOf<WindowsTray?>(null)
    private lateinit var window: Frame
    private var exiting = false
    private var inDialog = false
    private var lastProject: File? = null
    val trayAvailable get() = tray != null
    val canStart get() = status == BackendState.IDLE || status == BackendState.FAILED
    val canStop get() = status == BackendState.RUNNING || status == BackendState.STARTING
    private val backend = LocalBackend { next, error ->
        status = next
        tray?.update(next, canStart, canStop)
        if (exiting && canStart) exitApplication()
        else if (error != null) JOptionPane.showMessageDialog(parent(), error, TITLE, JOptionPane.WARNING_MESSAGE)
    }

    fun attach(frame: Frame, unminimize: () -> Unit) {
        window = frame
        tray = WindowsTray.install(
            restore = {
                unminimize()
                visible = true
                EventQueue.invokeLater {
                    frame.toFront()
                    frame.requestFocus()
                }
            },
            start = ::start, stop = ::stop, exit = ::exit,
        )
        // Windows tray-resident default: closing/minimizing hides unless the tray is unavailable.
        if (tray == null) {
            closeToTray = false
            minimizeToTray = false
        }
        tray?.update(status, canStart, canStop)
    }

    fun dispose() {
        tray?.remove()
        backend.stop()
    }

    fun hide() {
        if (trayAvailable && !inDialog) visible = false
    }

    fun closeWindow() {
        if (closeToTray && trayAvailable) hide() else exit()
    }

    fun pickFiles() {
        if (inDialog) return
        val chooser = JFileChooser(lastProject).apply {
            dialogTitle = "选择要导入的素材（可多选）"
            isMultiSelectionEnabled = true
            fileSelectionMode = JFileChooser.FILES_ONLY
        }
        if (chooser.showOpenDialog(parent()) == JFileChooser.APPROVE_OPTION) {
            val files = chooser.selectedFiles.toList()
            if (files.isNotEmpty()) lastProject = files.first().parentFile
            submitFiles(files)
        }
    }

    private fun parent() = window.takeIf { it.isShowing && it.extendedState and Frame.ICONIFIED == 0 }

    private inline fun dialog(action: () -> Unit) {
        if (inDialog || exiting) return
        inDialog = true
        try { action() } finally { inDialog = false }
    }

    private fun confirm(message: String, action: String): Boolean {
        val options = arrayOf("取消", action)
        return JOptionPane.showOptionDialog(
            parent(), message, TITLE, JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
            null, options, options.first(),
        ) == 1
    }

    fun start() = dialog {
        if (!canStart) return@dialog
        val chooser = JFileChooser(lastProject).apply {
            dialogTitle = "选择受信任的本机项目根目录（包含 server 和 .venv）"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        if (chooser.showOpenDialog(parent()) != JFileChooser.APPROVE_OPTION) return@dialog
        val root = chooser.selectedFile.toPath().toAbsolutePath().normalize()
        if (root.toString().startsWith("\\\\") || !isBackendProject(root)) {
            JOptionPane.showMessageDialog(parent(), "请选择本机完整项目根目录，需已准备 .venv 和桌面启动脚本。")
            return@dialog
        }
        if (confirm(
                "将运行所选项目的代码，仅监听 $ENDPOINT。\n$root\n\n" +
                    "需提前为进程配置后端 Bearer 鉴权，不加载 .env。\n" +
                    "后端会初始化项目数据库并恢复中断任务。\n请确认信任此目录，且没有其他后端使用同一数据库。",
                "启动本机后端",
            )) {
            lastProject = root.toFile()
            backend.start(root)
        }
    }

    fun stop() = dialog {
        if (canStop && confirm("仅停止本次启动的后端。请先确认任务已完成，停止可能需要等待。", "停止后端")) {
            backend.stop()
        }
    }

    fun exit() = dialog {
        if (canStart) {
            exitApplication()
        } else if (confirm("退出将等待本次启动的后端停止。请先确认任务已完成。", "停止并退出")) {
            exiting = true
            if (backend.canStart) exitApplication() else backend.stop()
        }
    }
}
