package com.edusing.chamcongtvbox

import com.edusing.chamcongtvbox.domain.model.AppConfig
import com.edusing.chamcongtvbox.domain.model.DeviceProtocol
import com.edusing.chamcongtvbox.domain.model.LanHostInfo
import com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceFormValidator
import com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddDeviceFlowTest {

    @Test
    fun `parsePastedUrl extracts IP, port, and HTTPS cleanly from Hikvision portal link`() {
        val https = AddDeviceFormValidator.parsePastedUrl("https://192.168.1.8/doc/index.html#/portal/login")
        assertNotNull(https)
        assertEquals("192.168.1.8", https!!.host)
        assertEquals("443", https.port)
        assertTrue(https.useHttps)

        val custom = AddDeviceFormValidator.parsePastedUrl("http://192.168.1.22:8080/isapi")
        assertNotNull(custom)
        assertEquals("192.168.1.22", custom!!.host)
        assertEquals("8080", custom.port)
        assertEquals(false, custom.useHttps)

        assertNull(AddDeviceFormValidator.parsePastedUrl("192.168.1.8"))
    }

    @Test
    fun `AddDeviceUiState separates detected attendance terminals from generic LAN hosts`() {
        val hosts = listOf(
            LanHostInfo("192.168.1.8", 80, isHikvisionTerminal = true, modelHint = "DS-K1T320MX"),
            LanHostInfo("192.168.1.1", 5005, reachableByPing = true),
            LanHostInfo("192.168.1.22", 5005, isFkTerminal = true),
        )
        val ui = AddDeviceUiState(discoveredHosts = hosts)
        assertEquals(2, ui.detectedTerminals.size)
        assertEquals(1, ui.otherLanHosts.size)
        assertEquals("192.168.1.1", ui.otherLanHosts[0].ip)
    }

    @Test
    fun `buildFromHost builds ready-to-connect DeviceConfig for both Hikvision and FK`() {
        val cfg = AppConfig(apiDomain = "api.paluzz.com", defaultHikUsername = "admin", defaultHikPassword = "SavedPassword")
        val hikHost = LanHostInfo("192.168.1.8", 80, isHikvisionTerminal = true, modelHint = "DS-K1T320MX", serialHint = "SN123")
        val hikDev = AddDeviceFormValidator.buildFromHost(hikHost, cfg, "admin", "SavedPassword")
        assertEquals(DeviceProtocol.HIKVISION_ISAPI, hikDev.protocol)
        assertEquals("DS-K1T320MX", hikDev.name)
        assertEquals("SN123", hikDev.serialNumber)
        assertEquals("SavedPassword", hikDev.accessPassword)

        val fkHost = LanHostInfo("192.168.1.50", 5005, isFkTerminal = true)
        val fkDev = AddDeviceFormValidator.buildFromHost(fkHost, cfg, "", "")
        assertEquals(DeviceProtocol.FK, fkDev.protocol)
        assertEquals(5005, fkDev.port)
    }

    @Test
    fun `AddDeviceUiState and AddDeviceViewModel always default to DeviceProtocol FK port 5005`() {
        val defaultUi = AddDeviceUiState()
        assertEquals(DeviceProtocol.FK, defaultUi.protocol)
        assertEquals("5005", defaultUi.port)

        assertTrue(com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceViewModel.MAX_ADD_DEVICE_SCAN_TIMEOUT_MS >= 35_000L)
        assertEquals(600L, com.edusing.chamcongtvbox.service.DeviceDiscoveryCoordinator.POST_DISCONNECT_SETTLE_MS)
        assertTrue(com.edusing.chamcongtvbox.service.DeviceDiscoveryCoordinator.MAX_DISCOVERY_DURATION_MS >= 35_000L)

        val emptyConfigRepo = object : com.edusing.chamcongtvbox.domain.repository.ConfigRepository {
            private val flow = kotlinx.coroutines.flow.MutableStateFlow(
                AppConfig(apiDomain = "https://paluzz.com", devices = emptyList(), defaultHikPassword = "EvenWithSavedHikPassMustDefaultToFk")
            )
            override val configFlow = flow
            override fun getConfig() = flow.value
            override fun getBranding() = com.edusing.chamcongtvbox.domain.model.BrandingConfig.forMode(flow.value.mode)
            override suspend fun switchMode(targetMode: com.edusing.chamcongtvbox.domain.model.AppMode) = flow.value
            override suspend fun saveConfig(config: AppConfig) { flow.value = config }
            override suspend fun updateDevices(devices: List<com.edusing.chamcongtvbox.domain.model.DeviceConfig>) { flow.value = flow.value.copy(devices = devices) }
            override suspend fun upsertSavedAccount(account: com.edusing.chamcongtvbox.domain.model.SavedAccount) = Unit
            override suspend fun removeSavedAccount(username: String) = Unit
            override suspend fun setAutoStartRunning(running: Boolean) = Unit
            override suspend fun clearActiveCredentials() = Unit
        }
        val noopLanRepo = object : com.edusing.chamcongtvbox.domain.repository.LanDiscoveryRepository {
            override suspend fun detectActiveSubnets(preferredIps: Set<String>) = emptyList<com.edusing.chamcongtvbox.domain.model.SubnetInfo>()
            override suspend fun detectActiveSubnet(): com.edusing.chamcongtvbox.domain.model.SubnetInfo? = null
            override suspend fun detectRoutableExtraPrefixes(localSubnets: List<com.edusing.chamcongtvbox.domain.model.SubnetInfo>, knownIps: Set<String>) = emptyList<String>()
            override suspend fun scanSubnetByPing(prefix: String, localIp: String?, configuredIps: Set<String>, port: Int, onProgress: (Int, Int) -> Unit) = emptyList<LanHostInfo>()
            override suspend fun scanLanHosts(configuredIps: Set<String>, port: Int, customPrefix: String?, onProgress: (Int, Int) -> Unit) = emptyList<LanHostInfo>()
            override suspend fun suggestFreeIp(port: Int, excludeIps: Set<String>): com.edusing.chamcongtvbox.domain.model.IpSuggestion? = null
        }
        val vm = com.edusing.chamcongtvbox.presentation.adddevice.AddDeviceViewModel(
            configRepository = emptyConfigRepo,
            scanLanDevicesUseCase = com.edusing.chamcongtvbox.domain.usecase.ScanLanDevicesUseCase(noopLanRepo, null),
            suggestFreeIpUseCase = com.edusing.chamcongtvbox.domain.usecase.SuggestFreeIpUseCase(noopLanRepo),
            attendanceEngine = null,
        )
        try {
            assertEquals(DeviceProtocol.FK, vm.uiState.value.protocol)
            assertEquals("5005", vm.uiState.value.port)

            vm.onProtocolChange(DeviceProtocol.HIKVISION_ISAPI)
            assertEquals(DeviceProtocol.FK, vm.uiState.value.protocol)
            assertEquals("5005", vm.uiState.value.port)

            vm.onIpChange("http://192.168.1.201/login")
            assertEquals(DeviceProtocol.FK, vm.uiState.value.protocol)
            assertEquals("192.168.1.201", vm.uiState.value.ip)
            assertEquals("5005", vm.uiState.value.port)
        } finally {
            vm.cancelAllAndPrepareExit()
        }
    }
}
