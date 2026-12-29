package com.furwolf.openvowifi.ui

import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.ui.screens.ConfigBusyTask
import com.furwolf.openvowifi.ui.screens.extractDialableFromClipboard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OpenVoWiFiViewModelTest {

    @Test
    fun cardInfoCacheIsStrictlyIsolatedBetweenOmapiAndUsb() {
        val vm = OpenVoWiFiViewModel()
        vm.updateCardInfoForMode(UsimClientFactory.READER_MODE_OMAPI, "OMAPI Three UK")
        vm.updateCardInfoForMode(UsimClientFactory.READER_MODE_USB_CCID, "USB DITO 51566")

        vm.updateState { it.copy(config = it.config.copy(readerMode = UsimClientFactory.READER_MODE_OMAPI)) }
        assertEquals("OMAPI Three UK", vm.uiState.activeCardInfoText())

        vm.updateState { it.copy(config = it.config.copy(readerMode = UsimClientFactory.READER_MODE_USB_CCID)) }
        assertEquals("USB DITO 51566", vm.uiState.activeCardInfoText())

        vm.updateCardInfoForMode(UsimClientFactory.READER_MODE_USB_CCID, "USB Updated")
        vm.updateState { it.copy(config = it.config.copy(readerMode = UsimClientFactory.READER_MODE_OMAPI)) }
        assertEquals("OMAPI Three UK", vm.uiState.activeCardInfoText())
    }

    @Test
    fun smsDraftsPersistPerPeerAndClearOnBlank() {
        val vm = OpenVoWiFiViewModel()
        vm.saveSmsDraft("Three UK", "BALANCE")
        vm.saveSmsDraft(OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY, "Hello")

        assertEquals("BALANCE", vm.uiState.smsDrafts["Three UK"])
        assertEquals("Hello", vm.uiState.smsDrafts[OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY])

        vm.saveSmsDraft("Three UK", "   ")
        assertNull(vm.uiState.smsDrafts["Three UK"])
        assertEquals("Hello", vm.uiState.smsDrafts[OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY])

        vm.clearSmsDraft(OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY)
        assertTrue(vm.uiState.smsDrafts.isEmpty())
    }

    @Test
    fun busyTaskEnforcesMutexAndSupportsCancellation() {
        val vm = OpenVoWiFiViewModel()
        val entered = CountDownLatch(1)
        val blocked = CountDownLatch(1)

        val started = vm.startBusyTask(ConfigBusyTask.READ_CARD) { isCancelled ->
            entered.countDown()
            try {
                blocked.await(2, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                assertTrue(isCancelled())
            }
        }
        assertTrue(started)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertEquals(ConfigBusyTask.READ_CARD, vm.uiState.activeBusyTask)

        val second = vm.startBusyTask(ConfigBusyTask.TEST_EPDG) {}
        assertFalse(second)

        val cancelled = vm.cancelBusyTask()
        assertEquals(ConfigBusyTask.READ_CARD, cancelled)
        assertNull(vm.uiState.activeBusyTask)
        blocked.countDown()

        val done = CountDownLatch(1)
        assertTrue(
            vm.startBusyTask(
                task = ConfigBusyTask.SIM_PROBE,
                onFinishedOnWorker = { done.countDown() }
            ) {}
        )
        assertTrue(done.await(2, TimeUnit.SECONDS))
        vm.clearBusyTaskIfFinished()
        assertNull(vm.uiState.activeBusyTask)
    }

    @Test
    fun glassBannerIgnoresBlankAndIncrementsSequence() {
        val vm = OpenVoWiFiViewModel()
        vm.showGlassBanner("   ")
        assertEquals(0L, vm.uiState.glassBannerSeq)

        vm.showGlassBanner("已复制")
        assertEquals("已复制", vm.uiState.glassBannerText)
        assertEquals(1L, vm.uiState.glassBannerSeq)

        vm.showGlassBanner("已复制")
        assertEquals(2L, vm.uiState.glassBannerSeq)
    }

    @Test
    fun formatsKnownAndUnknownRpErrorCauses() {
        assertEquals("RP-ERROR 21（SMSC 拒绝）", SmsRepository.formatRpErrorCause(21))
        assertEquals("RP-ERROR 38（网络故障）", SmsRepository.formatRpErrorCause(38))
        assertEquals("RP-ERROR 77", SmsRepository.formatRpErrorCause(77))
    }

    @Test
    fun extractsDialableCharactersFromClipboardText() {
        assertEquals("+447700900123", extractDialableFromClipboard("Tel: +44 7700-900 123 (UK)"))
        assertEquals("*100#", extractDialableFromClipboard("USSD *100# balance"))
        assertEquals("", extractDialableFromClipboard("No digits here"))
    }

    @Test
    fun defaultOmapiCardPlaceholderAndBusyTaskLabelUseReadSlotCopy() {
        assertEquals(
            "点击下方「读取卡槽」查看卡槽内的 SIM / eSIM 信息",
            OpenVoWiFiViewModel.defaultCardInfoForMode(UsimClientFactory.READER_MODE_OMAPI)
        )
        assertEquals("读取卡槽", ConfigBusyTask.READ_CARD.label)
    }
}
