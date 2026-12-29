package com.furwolf.openvowifi.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.ui.screens.ConfigBusyTask
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiUiState
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * UI-005 / UI-010: 轻量 ViewModel，配置变更（旋屏/分屏/字号）不丢草稿、拨号与读卡状态；
 * 同时托管 OMAPI / USB 独立卡信息缓存与可中断的互斥读卡/诊断任务队列。
 */
class OpenVoWiFiViewModel : ViewModel() {

    companion object {
        const val COMPOSE_DRAFT_KEY = "__compose__"

        fun defaultCardInfoForMode(mode: String): String =
            if (UsimClientFactory.isUsbMode(mode)) {
                "点击下方「读取 USB 卡」查看 USB CCID 读卡器内的 SIM / eSIM 信息"
            } else {
                "点击下方「读取当前卡」查看当前激活的 SIM / eSIM 信息"
            }

        fun defaultCardInfoByMode(): Map<String, String> = mapOf(
            UsimClientFactory.READER_MODE_OMAPI to defaultCardInfoForMode(UsimClientFactory.READER_MODE_OMAPI),
            UsimClientFactory.READER_MODE_USB_CCID to defaultCardInfoForMode(UsimClientFactory.READER_MODE_USB_CCID)
        )
    }

    var uiState by mutableStateOf(OpenVoWiFiUiState())
        private set

    var configLoaded: Boolean = false
    var initialProfileReadDone: Boolean = false
    var socks5ProbeSeq: Long = 0L

    private val busyLock = Any()
    private val busyTokenGen = AtomicLong(0L)
    @Volatile private var activeBusyToken: Long = 0L
    private var activeBusyFuture: Future<*>? = null

    val cardDiagIo: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SESTK-CardDiag").apply { isDaemon = true }
    }
    val probeDiagIo: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SESTK-ProbeDiag").apply { isDaemon = true }
    }

    fun updateState(transform: (OpenVoWiFiUiState) -> OpenVoWiFiUiState) {
        uiState = transform(uiState)
    }

    fun showGlassBanner(message: String) {
        if (message.isBlank()) return
        uiState = uiState.copy(
            glassBannerText = message,
            glassBannerSeq = uiState.glassBannerSeq + 1L
        )
    }

    fun updateCardInfoForMode(readerMode: String, infoText: String) {
        val key = UsimClientFactory.normalizeReaderMode(readerMode)
        val updated = uiState.cardInfoByMode.toMutableMap().apply { put(key, infoText) }
        uiState = uiState.copy(cardInfoByMode = updated)
    }

    fun saveSmsDraft(key: String, text: String) {
        val normalized = key.trim().ifEmpty { COMPOSE_DRAFT_KEY }
        val current = uiState.smsDrafts[normalized].orEmpty()
        if (text.isBlank()) {
            if (current.isEmpty() && !uiState.smsDrafts.containsKey(normalized)) return
            val next = uiState.smsDrafts.toMutableMap().apply { remove(normalized) }
            uiState = uiState.copy(smsDrafts = next)
        } else {
            if (current == text) return
            val next = uiState.smsDrafts.toMutableMap().apply { put(normalized, text) }
            uiState = uiState.copy(smsDrafts = next)
        }
    }

    fun clearSmsDraft(key: String) {
        saveSmsDraft(key, "")
    }

    fun updateDialNumber(number: String) {
        if (uiState.dialNumber == number) return
        uiState = uiState.copy(dialNumber = number)
    }

    fun setDialpadOpen(open: Boolean) {
        if (uiState.dialpadOpen == open) return
        uiState = uiState.copy(dialpadOpen = open)
    }

    /**
     * 启动互斥、可取消的读卡/诊断/Shizuku 任务；若已有任务运行返回 false。
     */
    fun startBusyTask(
        task: ConfigBusyTask,
        useProbePool: Boolean = false,
        onFinishedOnWorker: (cancelled: Boolean) -> Unit = {},
        work: (isCancelled: () -> Boolean) -> Unit
    ): Boolean {
        val token: Long
        synchronized(busyLock) {
            if (activeBusyToken != 0L) return false
            token = busyTokenGen.incrementAndGet()
            activeBusyToken = token
        }
        uiState = uiState.copy(activeBusyTask = task)
        val pool = if (useProbePool) probeDiagIo else cardDiagIo
        return try {
            val future = pool.submit {
                val cancelledCheck = { activeBusyToken != token || Thread.currentThread().isInterrupted }
                try {
                    work(cancelledCheck)
                } finally {
                    val wasCancelled = activeBusyToken != token || Thread.currentThread().isInterrupted
                    synchronized(busyLock) {
                        if (activeBusyToken == token) {
                            activeBusyToken = 0L
                            activeBusyFuture = null
                        }
                    }
                    onFinishedOnWorker(wasCancelled)
                }
            }
            synchronized(busyLock) {
                if (activeBusyToken == token) {
                    activeBusyFuture = future
                } else {
                    future.cancel(true)
                }
            }
            true
        } catch (_: Throwable) {
            synchronized(busyLock) {
                if (activeBusyToken == token) {
                    activeBusyToken = 0L
                    activeBusyFuture = null
                }
            }
            uiState = uiState.copy(activeBusyTask = null)
            false
        }
    }

    fun isBusyTokenCurrent(task: ConfigBusyTask): Boolean = synchronized(busyLock) {
        activeBusyToken != 0L && uiState.activeBusyTask == task
    }

    fun clearBusyTaskIfFinished() {
        val idle = synchronized(busyLock) { activeBusyToken == 0L }
        if (idle && uiState.activeBusyTask != null) {
            uiState = uiState.copy(activeBusyTask = null)
        }
    }

    fun cancelBusyTask(): ConfigBusyTask? {
        val cancelledTask = uiState.activeBusyTask
        val futureToCancel: Future<*>?
        synchronized(busyLock) {
            if (activeBusyToken == 0L) return null
            activeBusyToken = 0L
            futureToCancel = activeBusyFuture
            activeBusyFuture = null
        }
        futureToCancel?.cancel(true)
        uiState = uiState.copy(activeBusyTask = null)
        return cancelledTask
    }

    override fun onCleared() {
        cancelBusyTask()
        cardDiagIo.shutdownNow()
        probeDiagIo.shutdownNow()
        super.onCleared()
    }
}
