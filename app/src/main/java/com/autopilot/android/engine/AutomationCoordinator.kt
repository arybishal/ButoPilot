package com.autopilot.android.engine

import android.content.Context
import com.autopilot.android.data.local.DefaultProxySeedData
import com.autopilot.android.data.repository.HistoryRepository
import com.autopilot.android.data.repository.ProfileRepository
import com.autopilot.android.data.repository.ProxyRepository
import com.autopilot.android.domain.model.AutomationProfile
import com.autopilot.android.domain.model.DeviceCatalog
import com.autopilot.android.domain.model.ExecutionHistoryItem
import com.autopilot.android.domain.model.ExecutionMode
import com.autopilot.android.domain.model.ProfileStatus
import com.autopilot.android.domain.model.TabState
import com.autopilot.android.domain.model.proxy.CountryCodeValidator
import com.autopilot.android.domain.model.proxy.ProxyConfiguration
import com.autopilot.android.domain.model.proxy.ProxyHealthStatus
import com.autopilot.android.domain.model.proxy.ProxyProtocol
import com.autopilot.android.domain.validation.IntervalCalculator
import com.autopilot.android.domain.validation.UrlValidator
import com.autopilot.android.feature.diagnostics.execution.ExecutionErrorCategory
import com.autopilot.android.feature.diagnostics.execution.ExecutionEventTracker
import com.autopilot.android.feature.diagnostics.execution.ExecutionEventType
import com.autopilot.android.feature.scripting.AutoHumanBehaviourScript
import com.autopilot.android.feature.proxy.ProxyExecutionCoordinator
import com.autopilot.android.feature.proxy.ProxyHealthChecker
import com.autopilot.android.feature.proxy.source.GeonodeProxySourceAdapter
import com.autopilot.android.feature.proxy.source.ProxiflyProxySourceAdapter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class EngineState(
    val status: ProfileStatus = ProfileStatus.IDLE,
    val profile: AutomationProfile? = null,
    val activeProfiles: List<AutomationProfile> = emptyList(),
    val activeTabIndex: Int = 0,
    val totalTabs: Int = 1,
    val tabStates: List<TabState> = emptyList(),
    val totalActions: Int = 0,
    val totalScrolls: Int = 0,
    val totalClicks: Int = 0,
    val totalTasksDone: Int = 0,
    val elapsedSeconds: Long = 0,
    val statusMessage: String = "Idle",
    val memoryMb: Long = 0,
    val errorMessage: String? = null,
    val isMultiRun: Boolean = false,
    val currentProxyName: String? = null,
    val currentProxyLocation: String? = null,
    val currentProxyCountryCode: String? = null,
    val nextProxyRotationSeconds: Long = 600L,
    val currentSpoofDeviceLabel: String? = null,
    val isHeadlessHttpMode: Boolean = false
)

class AutomationCoordinator(
    private val context: Context,
    private val profileRepository: ProfileRepository,
    private val historyRepository: HistoryRepository,
    private val proxyRepository: ProxyRepository? = null,
    private val proxyExecutionCoordinator: ProxyExecutionCoordinator? = null,
    private val eventTracker: ExecutionEventTracker? = null,
    private val deviceSpoofManager: com.autopilot.android.core.system.DeviceSpoofManager? = null,
    private val proxyHealthChecker: ProxyHealthChecker? = null
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val resourceManager = ResourceManager(context)

    private val _engineState = MutableStateFlow(EngineState())
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    private var executionJob: Job? = null
    private var timerJob: Job? = null
    private var proxyRotationJob: Job? = null
    private var isPaused = false
    @Volatile
    private var activeVerifiedProxy: ProxyConfiguration? = null

    private var activeProfile: AutomationProfile? = null
    @Volatile
    private var lastBlockRotationAt: Long = 0L
    @Volatile
    private var activeProfilesList: List<AutomationProfile> = emptyList()
    private var startTimeMillis: Long = 0
    private var totalActionsExecuted = 0
    private var totalScrollsExecuted = 0
    private var totalClicksExecuted = 0
    private var totalTasksExecuted = 0
    var currentExecutionId: String = UUID.randomUUID().toString()
        private set

    val webViewManager: WebViewManager = WebViewManager(
        context = context,
        onProgressUpdate = { tabIndex, progress ->
            updateTabStates()
        },
        onNavigationStateChange = { tabIndex, isNavigating, title, url ->
            updateTabStates()
        },
        onErrorEncountered = { tabIndex, errorCode, description, failingUrl ->
            _engineState.value = _engineState.value.copy(
                errorMessage = "Tab $tabIndex error: $description on $failingUrl"
            )
            updateTabStates()

            // If active proxy causes connection or timeout errors, auto-rotate to another healthy proxy
            val activeProxy = proxyExecutionCoordinator?.activeProxy?.value
            val isProxyRelatedError = errorCode == -8 /* ERROR_TIMEOUT */ ||
                errorCode == -6 /* ERROR_CONNECT */ ||
                errorCode == -15 /* ERROR_PROXY_AUTHENTICATION_FAILED */ ||
                errorCode == -2 /* ERROR_HOST_LOOKUP */ ||
                description.contains("ERR_PROXY", ignoreCase = true) ||
                description.contains("ERR_TUNNEL", ignoreCase = true) ||
                description.contains("timed out", ignoreCase = true)

            // Rotate IP on Block: site answered 403/429/503 on the main frame.
            val isBlockResponse = errorCode == 403 || errorCode == 429 || errorCode == 503
            val rotateOnBlock = com.autopilot.android.feature.proxy.AutomationProxyPreferences
                .getRotateOnBlock(context, activeProfile?.id)
            val nowMs = System.currentTimeMillis()
            if (activeProxy != null && isBlockResponse && rotateOnBlock &&
                _engineState.value.status == ProfileStatus.RUNNING &&
                nowMs - lastBlockRotationAt > 60_000L
            ) {
                lastBlockRotationAt = nowMs
                scope.launch {
                    val rotated = rotateToNextHealthyProxy()
                    if (rotated) {
                        withContext(Dispatchers.Main) {
                            for (i in 0 until _engineState.value.totalTabs) {
                                webViewManager.reloadTab(i, activeProfile?.let(::randomWebViewUserAgent))
                            }
                        }
                    }
                }
            }

            if (activeProxy != null && isProxyRelatedError && _engineState.value.status == ProfileStatus.RUNNING) {
                scope.launch {
                    proxyRepository?.updateHealthStatus(
                        activeProxy.id,
                        ProxyHealthStatus.UNHEALTHY,
                        null,
                        "WebView failure $errorCode: $description"
                    )
                    val rotated = rotateToNextHealthyProxy()
                    // Reload tabs immediately so they recover and open the website with updated routing
                    withContext(Dispatchers.Main) {
                        for (i in 0 until _engineState.value.totalTabs) {
                            webViewManager.reloadTab(i, activeProfile?.let(::randomWebViewUserAgent))
                        }
                    }
                }
            }
        },
        activeProxyProvider = {
            proxyExecutionCoordinator?.activeProxy?.value
        }
    )

    private fun updateTabStates() {
        val currentStates = webViewManager.getAllTabStates()
        _engineState.value = _engineState.value.copy(
            tabStates = currentStates,
            memoryMb = resourceManager.getAvailableMemoryMb()
        )
    }

    /**
     * Starts execution for the given single profile.
     */
    fun start(profile: AutomationProfile) {
        if (_engineState.value.status == ProfileStatus.RUNNING) {
            stop()
        }

        activeProfile = profile
        activeProfilesList = listOf(profile)
        isPaused = false
        startTimeMillis = System.currentTimeMillis()
        totalActionsExecuted = 0
        totalScrollsExecuted = 0
        totalClicksExecuted = 0
        totalTasksExecuted = 0
        currentExecutionId = UUID.randomUUID().toString()

        eventTracker?.recordEvent(
            executionId = currentExecutionId,
            profileId = profile.id,
            eventType = ExecutionEventType.EXECUTION_REQUESTED,
            message = "Execution requested for profile '${profile.name}' (${profile.executionMode.displayName})"
        )
        eventTracker?.recordEvent(
            executionId = currentExecutionId,
            profileId = profile.id,
            eventType = ExecutionEventType.PROFILE_VALIDATED,
            message = "Validated profile: ${profile.urls.size} URLs, ${profile.tabCount} tabs"
        )

        _engineState.value = EngineState(
            status = ProfileStatus.RUNNING,
            profile = profile,
            activeProfiles = listOf(profile),
            isMultiRun = false,
            activeTabIndex = 0,
            totalTabs = profile.tabCount.coerceIn(AutomationProfile.MIN_TABS, AutomationProfile.MAX_TABS),
            statusMessage = "Initializing tabs and loading URLs...",
            memoryMb = resourceManager.getAvailableMemoryMb(),
            nextProxyRotationSeconds = 600L
        )

        // Start elapsed seconds timer
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (!isPaused && _engineState.value.status == ProfileStatus.RUNNING) {
                    val elapsed = (System.currentTimeMillis() - startTimeMillis) / 1000
                    _engineState.value = _engineState.value.copy(
                        elapsedSeconds = elapsed,
                        memoryMb = resourceManager.getAvailableMemoryMb()
                    )
                }
            }
        }

        // Start 10-Minute Healthy Proxy Auto-Rotation loop
        startProxyRotationLoop()

        // Start automation coroutine loop
        executionJob?.cancel()
        executionJob = scope.launch {
            var proxyLocked = false
            try {
                if (!ensureProxyForRun(profile)) {
                    val errMsg = "No verified proxy available. Execution aborted to prevent location leak."
                    eventTracker?.recordEvent(
                        executionId = currentExecutionId,
                        profileId = profile.id,
                        eventType = ExecutionEventType.EXECUTION_FAILED,
                        errorCategory = ExecutionErrorCategory.PROXY_UNAVAILABLE,
                        message = errMsg
                    )
                    _engineState.value = _engineState.value.copy(
                        status = ProfileStatus.ERROR,
                        statusMessage = errMsg,
                        errorMessage = errMsg
                    )
                    profileRepository.updateStatus(profile.id, ProfileStatus.ERROR)
                    return@launch
                }
                proxyLocked = true

                if (profile.enableSpoofing) {
                    val spoofManager = deviceSpoofManager
                    val device = DeviceCatalog.random(profile.deviceCategory)
                    val spoofValues = com.autopilot.android.core.system.SpoofValues(
                        model = device.model,
                        manufacturer = device.manufacturer,
                        versionRelease = device.versionRelease
                    )
                    val result = if (spoofManager != null &&
                        com.autopilot.android.core.system.RootChecker.checkRootAccess()
                    ) spoofManager.apply(spoofValues) else null
                    _engineState.value = _engineState.value.copy(
                        currentSpoofDeviceLabel = device.label
                    )
                    eventTracker?.recordEvent(
                        executionId = currentExecutionId,
                        profileId = profile.id,
                        eventType = ExecutionEventType.PROFILE_VALIDATED,
                        message = when {
                            spoofManager == null -> "Device spoofing unavailable (manager not configured)"
                            result == null -> "Device spoofing requested (root not granted)"
                            result.ok -> "Device spoofing applied to ${result.applied} properties (${device.label})"
                            else -> "Device spoofing partly applied (${result.applied} ok, ${result.failed} failed)"
                        }
                    )
                }

                // Update profile status in DB
                profileRepository.updateStatus(profile.id, ProfileStatus.RUNNING)

                runAutomationLoop(profile)

            } catch (e: CancellationException) {
                // Normal cancellation on stop
            } catch (e: Exception) {
                val category = if (e.message?.contains("WebView", ignoreCase = true) == true ||
                    e.cause?.javaClass?.simpleName?.contains("WebView", ignoreCase = true) == true
                ) {
                    ExecutionErrorCategory.WEBVIEW_INITIALIZATION_FAILED
                } else {
                    ExecutionErrorCategory.UNKNOWN_ERROR
                }
                eventTracker?.recordEvent(
                    executionId = currentExecutionId,
                    profileId = profile.id,
                    eventType = ExecutionEventType.EXECUTION_FAILED,
                    errorCategory = category,
                    message = "Execution loop encountered exception: ${e.message}"
                )
                _engineState.value = _engineState.value.copy(
                    status = ProfileStatus.ERROR,
                    statusMessage = "Error: ${e.message}",
                    errorMessage = e.message
                )
                profileRepository.updateStatus(profile.id, ProfileStatus.ERROR)
            } finally {
                proxyRotationJob?.cancel()
                webViewManager.setScriptOnPageFinished(null)
                deviceSpoofManager?.restore()
                if (proxyLocked) {
                    proxyExecutionCoordinator?.resetAndRelease()
                }
                recordSessionHistory(ProfileStatus.COMPLETED)
            }
        }
    }

    /**
     * Starts execution for multiple profiles concurrently.
     */
    fun startMultiple(profiles: List<AutomationProfile>) {
        if (profiles.isEmpty()) return
        if (profiles.size == 1) {
            start(profiles.first())
            return
        }

        if (_engineState.value.status == ProfileStatus.RUNNING) {
            stop()
        }

        activeProfilesList = profiles
        activeProfile = profiles.first()
        isPaused = false
        startTimeMillis = System.currentTimeMillis()
        totalActionsExecuted = 0
        totalScrollsExecuted = 0
        totalClicksExecuted = 0
        totalTasksExecuted = 0
        currentExecutionId = UUID.randomUUID().toString()

        val totalTabsSum = profiles.sumOf { it.tabCount.coerceIn(1, 200) }.coerceIn(1, 200)

        _engineState.value = EngineState(
            status = ProfileStatus.RUNNING,
            profile = profiles.first(),
            activeProfiles = profiles,
            isMultiRun = true,
            activeTabIndex = 0,
            totalTabs = totalTabsSum,
            statusMessage = "Starting ${profiles.size} automations concurrently across $totalTabsSum total tabs...",
            memoryMb = resourceManager.getAvailableMemoryMb(),
            nextProxyRotationSeconds = 600L
        )

        // Elapsed seconds timer
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (!isPaused && _engineState.value.status == ProfileStatus.RUNNING) {
                    val elapsed = (System.currentTimeMillis() - startTimeMillis) / 1000
                    _engineState.value = _engineState.value.copy(
                        elapsedSeconds = elapsed,
                        memoryMb = resourceManager.getAvailableMemoryMb()
                    )
                }
            }
        }

        // 10-Minute Proxy Auto-Rotation loop
        startProxyRotationLoop()

        // Multi-Profile Execution loop
        executionJob?.cancel()
        executionJob = scope.launch {
            var proxyLocked = false
            try {
                val proxyProfile = profiles.firstOrNull { !it.proxyId.isNullOrBlank() || it.enableFreeProxy }
                    ?: profiles.first()
                if (!ensureProxyForRun(proxyProfile)) {
                    val errMsg = "No verified proxy available. Multi-run aborted to prevent location leak."
                    eventTracker?.recordEvent(
                        executionId = currentExecutionId,
                        profileId = "multi",
                        eventType = ExecutionEventType.EXECUTION_FAILED,
                        errorCategory = ExecutionErrorCategory.PROXY_UNAVAILABLE,
                        message = errMsg
                    )
                    _engineState.value = _engineState.value.copy(
                        status = ProfileStatus.ERROR,
                        statusMessage = errMsg,
                        errorMessage = errMsg
                    )
                    profiles.forEach { p -> profileRepository.updateStatus(p.id, ProfileStatus.ERROR) }
                    return@launch
                }
                proxyLocked = true

                // Mark all profiles running in database
                profiles.forEach { p ->
                    profileRepository.updateStatus(p.id, ProfileStatus.RUNNING)
                }

                // Partition and initialize tabs per profile
                var globalTabOffset = 0
                val profileTabRanges = mutableListOf<Triple<AutomationProfile, Int, Int>>()

                var webViewAvailable = true
                withContext(Dispatchers.Main) {
                    for (prof in profiles) {
                        val tabCount = prof.tabCount.coerceIn(1, 200)
                        val startIdx = globalTabOffset
                        val endIdx = (startIdx + tabCount).coerceAtMost(200)
                        profileTabRanges.add(Triple(prof, startIdx, endIdx))

                        val urls = if (prof.urls.isNotEmpty()) prof.urls else listOf("https://example.com")
                        if (webViewAvailable) {
                            for (tabIdx in startIdx until endIdx) {
                                val targetUrl = urls[(tabIdx - startIdx) % urls.size]
                                val created = webViewManager.createOrGetTab(tabIdx, prof)
                                if (created == null) {
                                    webViewAvailable = false
                                    break
                                }
                                webViewManager.loadUrl(tabIdx, targetUrl, randomWebViewUserAgent(prof))
                            }
                        }
                        globalTabOffset = endIdx
                        if (globalTabOffset >= 200) break
                    }
                    if (webViewAvailable && globalTabOffset > 0) {
                        webViewManager.selectTab(0)
                    }
                }

                _engineState.value = _engineState.value.copy(
                    totalTabs = globalTabOffset,
                    statusMessage = if (webViewAvailable) {
                        "All ${profiles.size} automations running concurrently across $globalTabOffset tabs."
                    } else {
                        "WebView unavailable; running ${profiles.size} automations in headless HTTP mode."
                    }
                )

                // Launch parallel worker for each profile
                coroutineScope {
                    profileTabRanges.forEach { (prof, startIdx, endIdx) ->
                        launch {
                            runProfileTabLoop(prof, startIdx, endIdx)
                        }
                    }
                }

            } catch (e: CancellationException) {
                // Stopped normally
            } catch (e: Exception) {
                _engineState.value = _engineState.value.copy(
                    status = ProfileStatus.ERROR,
                    statusMessage = "Multi-Run Error: ${e.message}",
                    errorMessage = e.message
                )
                profiles.forEach { p ->
                    profileRepository.updateStatus(p.id, ProfileStatus.ERROR)
                }
            } finally {
                proxyRotationJob?.cancel()
                webViewManager.setScriptOnPageFinished(null)
                deviceSpoofManager?.restore()
                if (proxyLocked) {
                    proxyExecutionCoordinator?.resetAndRelease()
                }
                recordSessionHistory(ProfileStatus.COMPLETED)
            }
        }
    }

    private suspend fun runProfileTabLoop(profile: AutomationProfile, startTab: Int, endTab: Int) {
        val tabSpan = (endTab - startTab).coerceAtLeast(1)
        var relativeTab = 0

        while (scope.isActive) {
            if (resourceManager.isMemoryCriticallyLow()) {
                delay(5000)
                continue
            }
            while (isPaused && scope.isActive) {
                delay(500)
            }
            if (!scope.isActive) break

            val currentTab = startTab + relativeTab

            if (webViewManager.getWebView(currentTab) == null) {
                val urls = if (profile.urls.isNotEmpty()) profile.urls else listOf("https://example.com")
                val targetUrl = urls[relativeTab % urls.size]
                val statusDesc = executeHeadlessHttpVisit(targetUrl, profile)
                _engineState.value = _engineState.value.copy(
                    statusMessage = "Headless HTTP (${profile.name}): $statusDesc"
                )
                val waitMs = IntervalCalculator.getNextRefreshDelayMs(
                    profile.refreshIntervalSec,
                    profile.randomizeIntervals,
                    profile.minRefreshIntervalSec,
                    profile.maxRefreshIntervalSec
                )
                delay(waitMs.coerceAtLeast(1000L))
                relativeTab = (relativeTab + 1) % tabSpan
            } else {
                when (profile.executionMode) {
                    ExecutionMode.SIMPLE_SCROLL_REFRESH -> {
                        executeSimpleScrollRefresh(profile, currentTab)
                    }
                    ExecutionMode.DEEP_SCROLL -> {
                        executeDeepScroll(profile, currentTab)
                    }
                    ExecutionMode.AUTO_HUMAN_BEHAVIOUR -> {
                        delay(1000L)
                    }
                    ExecutionMode.TAB_SWITCHING -> {
                        executeTabSwitching(profile, currentTab)
                        relativeTab = (relativeTab + 1) % tabSpan
                    }
                    ExecutionMode.CUSTOM_JAVASCRIPT -> {
                        executeSandboxedJavaScript(profile, currentTab)
                    }
                }
            }

            totalActionsExecuted++
            _engineState.value = _engineState.value.copy(
                totalActions = totalActionsExecuted
            )
        }
    }

    /**
     * Starts background 10-minute proxy rotation loop.
     */
    private fun startProxyRotationLoop() {
        proxyRotationJob?.cancel()
        proxyRotationJob = scope.launch {
            var seconds = 600L
            while (isActive) {
                delay(1000L)
                if (!isPaused && _engineState.value.status == ProfileStatus.RUNNING) {
                    seconds--
                    _engineState.value = _engineState.value.copy(
                        nextProxyRotationSeconds = seconds
                    )
                    if (seconds <= 0) {
                        rotateToNextHealthyProxy()
                        seconds = 600L
                    }
                }
            }
        }
    }

    /**
     * Verifies the candidate's exit IP, then applies the WebView override.
     * Returns false when routing cannot be proven active so callers can fail closed.
     */
    private suspend fun applyVerifiedProxy(proxy: ProxyConfiguration, relock: Boolean = true): Boolean {
        val coordinator = proxyExecutionCoordinator ?: return true
        var location = proxy.getDisplayRegion().takeIf { it != "Unknown" }
        var countryCode = CountryCodeValidator.normalize(proxy.region)

        val checker = proxyHealthChecker
        if (checker != null) {
            val result = withTimeoutOrNull(5000L) { checker.checkHealth(proxy) }
            if (result == null || result.status != ProxyHealthStatus.HEALTHY) {
                val reason = result?.errorMessage ?: "Proxy verification timed out"
                val dropped = try {
                    com.autopilot.android.AutoPilotApplication.instance.proxyMaintenanceManager
                        .dropDeadProxy(proxy, reason)
                    true
                } catch (_: Throwable) {
                    false
                }
                if (!dropped) {
                    proxyRepository?.updateHealthStatus(
                        proxy.id,
                        result?.status ?: ProxyHealthStatus.TIMEOUT,
                        result?.latencyMs,
                        reason
                    )
                }
                return false
            }
            location = result.locationLabel
            countryCode = CountryCodeValidator.normalize(result.exitCountry) ?: countryCode
        }

        if (relock) coordinator.acquireAndApply(proxy) else coordinator.updateProxy(proxy)
        val canUseHeadlessHttpProxy = !webViewManager.isWebViewAvailable() ||
            !com.autopilot.android.feature.proxy.ProxyCompatibilityChecker.isProxyOverrideSupported()
        if (!coordinator.isProxyActive.value && !canUseHeadlessHttpProxy) return false

        activeVerifiedProxy = proxy
        _engineState.value = _engineState.value.copy(
            statusMessage = "Connected through proxy: ${proxy.name} (${location ?: "location unknown"})",
            currentProxyName = "${proxy.name} (${proxy.protocol.displayName} ${proxy.host}:${proxy.port})",
            currentProxyLocation = location,
            currentProxyCountryCode = countryCode
        )
        return true
    }

    private suspend fun ensureProxyForRun(profile: AutomationProfile): Boolean {
        val repo = proxyRepository ?: return true
        val coordinator = proxyExecutionCoordinator ?: return true
        val configuredId = profile.proxyId?.takeIf { it.isNotBlank() }

        if (configuredId != null) {
            // An explicitly chosen proxy must work; never leak its session over the device connection.
            val configured = repo.getProxyById(configuredId)
            if (configured == null || !configured.enabled || !applyVerifiedProxy(configured)) return false
            return true
        }

        val freeProxy = if (profile.enableFreeProxy) obtainHealthyFreeProxy() else null
        if (freeProxy != null && applyVerifiedProxy(freeProxy)) return true

        activeVerifiedProxy = null
        coordinator.acquireAndApply(null)
        _engineState.value = _engineState.value.copy(
            statusMessage = "No verified proxy available; running with direct connection (location not masked).",
            currentProxyName = null,
            currentProxyLocation = null,
            currentProxyCountryCode = null
        )
        return true
    }

    /**
     * Resolves and verifies a healthy free proxy.
     * If the local database has no proxies, automatically imports fresh ones from public sources.
     * Verifies proxy health to prevent hanging on dead or broken proxies.
     */
    suspend fun obtainHealthyFreeProxy(): ProxyConfiguration? {
        val repo = proxyRepository ?: return null
        val checker = proxyHealthChecker

        var allProxies = repo.getAllProxies().filter { it.enabled }

        // If repository is empty or only has dead proxies, fetch fresh free proxies
        if (allProxies.isEmpty() || allProxies.all { it.lastHealthStatus == ProxyHealthStatus.UNHEALTHY || it.lastHealthStatus == ProxyHealthStatus.TIMEOUT }) {
            _engineState.value = _engineState.value.copy(
                statusMessage = "Fetching fresh free proxies from network..."
            )
            try {
                val proxifly = ProxiflyProxySourceAdapter()
                val res = proxifly.fetchProxies(protocolFilter = ProxyProtocol.HTTP)
                if (res.success && res.validProxies.isNotEmpty()) {
                    repo.saveProxies(res.validProxies.take(30))
                    allProxies = repo.getAllProxies().filter { it.enabled }
                }
            } catch (e: Exception) {
                try {
                    val geonode = GeonodeProxySourceAdapter()
                    val geoRes = geonode.fetchProxies()
                    if (geoRes.success && geoRes.validProxies.isNotEmpty()) {
                        repo.saveProxies(geoRes.validProxies.take(30))
                        allProxies = repo.getAllProxies().filter { it.enabled }
                    }
                } catch (e2: Exception) {
                    // Ignore fallback failure
                }
            }
            if (allProxies.isEmpty()) {
                repo.saveProxies(DefaultProxySeedData.getSeedProxies())
                allProxies = repo.getAllProxies().filter { it.enabled }
            }
        }

        if (allProxies.isEmpty()) return null

        val prefs = context.getSharedPreferences("proxy_settings", Context.MODE_PRIVATE)
        val preferredRegion = prefs.getString("preferred_proxy_region", "AUTO") ?: "AUTO"
        val selectionMode = com.autopilot.android.feature.proxy.AutomationProxyPreferences.getMode(
            context,
            activeProfile?.id
        )
        val topTierCodes = com.autopilot.android.feature.proxy.AutomaticProxyGenerator.countryCodesForTier(
            com.autopilot.android.feature.proxy.ProxyTier.TOP_TIER
        )

        val selectedCountry = com.autopilot.android.feature.proxy.AutomationProxyPreferences.getCountry(
            context,
            activeProfile?.id
        )
        var candidatePool = when (selectionMode) {
            com.autopilot.android.feature.proxy.FreeProxySelectionMode.TOP_TIER_ONLY ->
                allProxies.filter { proxy ->
                    val code = CountryCodeValidator.normalize(proxy.region)
                    code != null && topTierCodes.contains(code)
                }
            com.autopilot.android.feature.proxy.FreeProxySelectionMode.SELECT_COUNTRY ->
                allProxies.filter { proxy ->
                    CountryCodeValidator.normalize(proxy.region) == selectedCountry
                }
            else -> allProxies
        }

        if (candidatePool.isEmpty() && selectionMode != com.autopilot.android.feature.proxy.FreeProxySelectionMode.RANDOM) {
            try {
                val genCountries = if (selectionMode == com.autopilot.android.feature.proxy.FreeProxySelectionMode.SELECT_COUNTRY) {
                    setOf(selectedCountry)
                } else {
                    topTierCodes
                }
                val genRes = com.autopilot.android.feature.proxy.AutomaticProxyGenerator().generate(
                    request = com.autopilot.android.feature.proxy.ProxyGenerationRequest(
                        countries = genCountries,
                        tier = com.autopilot.android.feature.proxy.AutomaticProxyGenerator.tierForCountry(genCountries.firstOrNull()),
                        quantity = 60
                    ),
                    existingProxies = allProxies
                )
                if (genRes.success && genRes.generatedProxies.isNotEmpty()) {
                    repo.saveProxies(genRes.generatedProxies)
                    candidatePool = if (selectionMode == com.autopilot.android.feature.proxy.FreeProxySelectionMode.SELECT_COUNTRY) {
                        genRes.generatedProxies.filter {
                            CountryCodeValidator.normalize(it.region) == selectedCountry
                        }
                    } else {
                        genRes.generatedProxies
                    }
                }
            } catch (_: Exception) {}
        }

        if (candidatePool.isEmpty()) return null

        // Sort: preferred region first, verified HEALTHY first; shuffle for RANDOM mode.
        val healthyPool = candidatePool.filter { it.lastHealthStatus == ProxyHealthStatus.HEALTHY }
        val otherPool = candidatePool.filter { it.lastHealthStatus != ProxyHealthStatus.HEALTHY }
        val orderedPool = if (selectionMode == com.autopilot.android.feature.proxy.FreeProxySelectionMode.RANDOM) {
            healthyPool.shuffled() + otherPool.shuffled()
        } else {
            healthyPool.sortedBy { it.lastLatencyMs ?: Long.MAX_VALUE } + otherPool
        }
        val sorted = orderedPool.sortedBy {
            if (preferredRegion != "AUTO") {
                val matches = if (preferredRegion == "UNKNOWN") it.region.isNullOrBlank()
                else it.region?.equals(preferredRegion, ignoreCase = true) == true
                if (matches) 0 else 1
            } else 0
        }

        val now = System.currentTimeMillis()
        // Probe candidates to guarantee the proxy can route HTTP traffic cleanly
        for (candidate in sorted.take(8)) {
            val isRecentlyHealthy = candidate.lastHealthStatus == ProxyHealthStatus.HEALTHY &&
                candidate.lastTestedAt != null &&
                (now - candidate.lastTestedAt) < 180_000L // Verified in last 3 min

            if (isRecentlyHealthy) {
                return candidate
            }

            if (checker != null) {
                _engineState.value = _engineState.value.copy(
                    statusMessage = "Testing free proxy reachability: ${candidate.host}:${candidate.port}..."
                )
                try {
                    val testResult = withTimeoutOrNull(3500L) {
                        checker.checkHealth(candidate)
                    }
                    if (testResult != null) {
                        repo.updateHealthStatus(candidate.id, testResult.status, testResult.latencyMs, testResult.errorMessage)
                        if (testResult.status == ProxyHealthStatus.HEALTHY) {
                            return candidate.copy(
                                lastHealthStatus = ProxyHealthStatus.HEALTHY,
                                lastLatencyMs = testResult.latencyMs,
                                lastTestedAt = System.currentTimeMillis()
                            )
                        }
                    } else {
                        repo.updateHealthStatus(candidate.id, ProxyHealthStatus.TIMEOUT, 3500L, "Health probe timed out")
                    }
                } catch (e: Exception) {
                    repo.updateHealthStatus(candidate.id, ProxyHealthStatus.UNHEALTHY, null, e.message)
                }
            } else {
                return candidate
            }
        }

        // Return null if no proxy is verified healthy, allowing safe fallback to direct connection
        return null
    }

    /**
     * Rotates to the next healthy, verified proxy in the database.
     */
    suspend fun rotateToNextHealthyProxy(): Boolean {
        val repo = proxyRepository ?: return false
        var allProxies = repo.getAllProxies().filter { it.enabled }

        // If proxies are empty or all marked unhealthy, try to fetch fresh proxies
        if (allProxies.isEmpty() || allProxies.all { it.lastHealthStatus == ProxyHealthStatus.UNHEALTHY || it.lastHealthStatus == ProxyHealthStatus.TIMEOUT }) {
            try {
                val proxifly = ProxiflyProxySourceAdapter()
                val res = proxifly.fetchProxies(protocolFilter = ProxyProtocol.HTTP)
                if (res.success && res.validProxies.isNotEmpty()) {
                    repo.saveProxies(res.validProxies.take(30))
                    allProxies = repo.getAllProxies().filter { it.enabled }
                }
            } catch (e: Exception) {
                // Ignore fallback
            }
            if (allProxies.isEmpty()) {
                repo.saveProxies(DefaultProxySeedData.getSeedProxies())
                allProxies = repo.getAllProxies().filter { it.enabled }
            }
        }

        if (allProxies.isEmpty()) return false

        val selectionMode = com.autopilot.android.feature.proxy.AutomationProxyPreferences.getMode(
            context,
            activeProfile?.id
        )
        val topTierCodes = com.autopilot.android.feature.proxy.AutomaticProxyGenerator.countryCodesForTier(
            com.autopilot.android.feature.proxy.ProxyTier.TOP_TIER
        )
        val selectedCountry = com.autopilot.android.feature.proxy.AutomationProxyPreferences.getCountry(
            context,
            activeProfile?.id
        )
        val modeFiltered = when (selectionMode) {
            com.autopilot.android.feature.proxy.FreeProxySelectionMode.TOP_TIER_ONLY ->
                allProxies.filter { proxy ->
                    val code = CountryCodeValidator.normalize(proxy.region)
                    code != null && topTierCodes.contains(code)
                }.ifEmpty { allProxies }
            com.autopilot.android.feature.proxy.FreeProxySelectionMode.SELECT_COUNTRY ->
                allProxies.filter { proxy ->
                    CountryCodeValidator.normalize(proxy.region) == selectedCountry
                }
            else -> allProxies
        }

        val currentActive = activeVerifiedProxy ?: proxyExecutionCoordinator?.activeProxy?.value
        val healthyPool = modeFiltered.filter { it.lastHealthStatus == ProxyHealthStatus.HEALTHY }
        val otherPool = modeFiltered.filter { it.lastHealthStatus != ProxyHealthStatus.HEALTHY }
        val sortedHealthyFirst = if (selectionMode == com.autopilot.android.feature.proxy.FreeProxySelectionMode.RANDOM) {
            healthyPool.shuffled() + otherPool.shuffled()
        } else {
            healthyPool.sortedBy { it.lastLatencyMs ?: Long.MAX_VALUE } + otherPool
        }
        val candidates = if (sortedHealthyFirst.size > 1 && currentActive != null) {
            sortedHealthyFirst.filter { it.id != currentActive.id } + listOf(currentActive)
        } else {
            sortedHealthyFirst
        }

        for (candidate in candidates.take(10)) {
            if (!applyVerifiedProxy(candidate, relock = false)) continue
            val proxyDesc = "${candidate.name} (${candidate.protocol.displayName} ${candidate.host}:${candidate.port})"
            _engineState.value = _engineState.value.copy(
                currentProxyName = proxyDesc,
                nextProxyRotationSeconds = 600L,
                statusMessage = "Rotated to healthy proxy: ${candidate.name}"
            )
            eventTracker?.recordEvent(
                executionId = currentExecutionId,
                profileId = activeProfile?.id ?: "multi",
                eventType = ExecutionEventType.PROXY_SELECTED,
                message = "Proxy Rotation: Switched to healthy proxy $proxyDesc"
            )
            withContext(Dispatchers.Main) {
                for (i in 0 until _engineState.value.totalTabs) {
                    webViewManager.reloadTab(i, activeProfile?.let(::randomWebViewUserAgent))
                }
            }
            return true
        }
        return false
    }

    /**
     * Manually triggers immediate rotation to the next healthy proxy.
     */
    /** Adds a new tab to the running automation and loads the profile URL in it. */
    fun addTab() {
        val profile = activeProfile ?: return
        val newIndex = _engineState.value.totalTabs
        if (newIndex >= AutomationProfile.MAX_TABS) return
        val urls = if (profile.urls.isNotEmpty()) profile.urls else listOf("https://example.com")
        scope.launch {
            val created = withContext(Dispatchers.Main) {
                webViewManager.createOrGetTab(newIndex, profile)
            } ?: return@launch
            _engineState.value = _engineState.value.copy(
                totalTabs = newIndex + 1,
                statusMessage = "Tab ${newIndex + 1} added"
            )
            withContext(Dispatchers.Main) {
                webViewManager.loadUrl(newIndex, urls[newIndex % urls.size], randomWebViewUserAgent(profile))
                webViewManager.selectTab(newIndex)
            }
        }
    }

    fun rotateProxyNow() {
        scope.launch {
            _engineState.value = _engineState.value.copy(
                statusMessage = "Rotating to next healthy proxy..."
            )
            val rotated = rotateToNextHealthyProxy()
            if (!rotated) {
                _engineState.value = _engineState.value.copy(
                    statusMessage = "No other verified healthy proxy available to rotate."
                )
            }
        }
    }

    /**
     * Rotates the spoofed device profile (system properties when rooted + browser User-Agent).
     */
    fun rotateSpoofDeviceNow() {
        scope.launch {
            val category = activeProfile?.deviceCategory ?: com.autopilot.android.domain.model.DeviceCategory.ALL
            val currentLabel = _engineState.value.currentSpoofDeviceLabel
            var nextDevice = DeviceCatalog.random(category)
            if (currentLabel != null) {
                repeat(4) {
                    if (nextDevice.label != currentLabel) return@repeat
                    nextDevice = DeviceCatalog.random(category)
                }
            }

            val spoofManager = deviceSpoofManager
            val appliedRoot = if (spoofManager != null &&
                com.autopilot.android.core.system.RootChecker.checkRootAccess()
            ) {
                spoofManager.apply(
                    com.autopilot.android.core.system.SpoofValues(
                        model = nextDevice.model,
                        manufacturer = nextDevice.manufacturer,
                        versionRelease = nextDevice.versionRelease
                    )
                ).ok
            } else {
                false
            }

            _engineState.value = _engineState.value.copy(
                currentSpoofDeviceLabel = nextDevice.label,
                statusMessage = if (appliedRoot) {
                    "Rotated spoof device & UA to ${nextDevice.label}"
                } else {
                    "Rotated browser device profile to ${nextDevice.label}"
                }
            )
            eventTracker?.recordEvent(
                executionId = currentExecutionId,
                profileId = activeProfile?.id ?: "multi",
                eventType = ExecutionEventType.PROFILE_VALIDATED,
                message = "Rotated spoof device to ${nextDevice.label}"
            )

            withContext(Dispatchers.Main) {
                for (i in 0 until _engineState.value.totalTabs) {
                    webViewManager.reloadTab(i, nextDevice.userAgent)
                }
            }
        }
    }

    /**
     * Pauses the active automation loop.
     */
    fun pause() {
        if (_engineState.value.status == ProfileStatus.RUNNING) {
            isPaused = true
            _engineState.value = _engineState.value.copy(
                status = ProfileStatus.PAUSED,
                statusMessage = "Automation Paused"
            )
            activeProfile?.let {
                eventTracker?.recordEvent(
                    executionId = currentExecutionId,
                    profileId = it.id,
                    eventType = ExecutionEventType.EXECUTION_PAUSED,
                    message = "Automation loop paused"
                )
                scope.launch { profileRepository.updateStatus(it.id, ProfileStatus.PAUSED) }
            }
        }
    }

    /**
     * Resumes the paused automation loop.
     */
    fun resume() {
        if (_engineState.value.status == ProfileStatus.PAUSED) {
            isPaused = false
            _engineState.value = _engineState.value.copy(
                status = ProfileStatus.RUNNING,
                statusMessage = "Automation Resumed"
            )
            activeProfile?.let {
                eventTracker?.recordEvent(
                    executionId = currentExecutionId,
                    profileId = it.id,
                    eventType = ExecutionEventType.EXECUTION_RESUMED,
                    message = "Automation loop resumed"
                )
                scope.launch { profileRepository.updateStatus(it.id, ProfileStatus.RUNNING) }
            }
        }
    }

    /**
     * Stops the automation, clears resources, and destroys WebViews.
     */
    fun stop() {
        isPaused = false
        proxyRotationJob?.cancel()
        proxyRotationJob = null
        executionJob?.cancel()
        timerJob?.cancel()
        executionJob = null
        timerJob = null

        val profs = activeProfilesList
        val prof = activeProfile
        val status = _engineState.value.status

        _engineState.value = _engineState.value.copy(
            status = ProfileStatus.IDLE,
            statusMessage = "Automation Stopped",
            activeTabIndex = 0,
            activeProfiles = emptyList(),
            isMultiRun = false
        )

        webViewManager.destroyAll()
        webViewManager.setScriptOnPageFinished(null)

        scope.launch {
            try {
                proxyExecutionCoordinator?.resetAndRelease()
            } catch (e: Exception) {
                // Safe cleanup
            }
            profs.forEach { p ->
                profileRepository.updateStatus(p.id, ProfileStatus.IDLE)
            }
            if (prof != null && prof !in profs) {
                profileRepository.updateStatus(prof.id, ProfileStatus.IDLE)
            }
            recordSessionHistory(if (status == ProfileStatus.ERROR) ProfileStatus.ERROR else ProfileStatus.COMPLETED)
        }
    }

    private suspend fun runAutomationLoop(profile: AutomationProfile) {
        val totalTabs = profile.tabCount.coerceIn(AutomationProfile.MIN_TABS, AutomationProfile.MAX_TABS)
        val urls = if (profile.urls.isNotEmpty()) profile.urls else listOf("https://example.com")

        webViewManager.setScriptOnPageFinished(
            if (profile.executionMode == ExecutionMode.AUTO_HUMAN_BEHAVIOUR) AutoHumanBehaviourScript.SCRIPT else null
        )

        // Step 1: Initialize all configured tabs on UI thread
        var headlessFallback = false
        withContext(Dispatchers.Main) {
            for (tabIdx in 0 until totalTabs) {
                val targetUrl = urls[tabIdx % urls.size]
                val created = webViewManager.createOrGetTab(tabIdx, profile)
                if (created == null) {
                    headlessFallback = true
                    break
                }
                eventTracker?.recordEvent(
                    executionId = currentExecutionId,
                    profileId = profile.id,
                    eventType = ExecutionEventType.WEBVIEW_INITIALIZED,
                    message = "Tab $tabIdx initialized"
                )
                webViewManager.loadUrl(tabIdx, targetUrl, randomWebViewUserAgent(profile))
                eventTracker?.recordEvent(
                    executionId = currentExecutionId,
                    profileId = profile.id,
                    eventType = ExecutionEventType.URL_NAVIGATION_STARTED,
                    message = "Tab $tabIdx loading: ${ExecutionEventTracker.sanitizeUrl(targetUrl)}"
                )
            }
            if (!headlessFallback) {
                webViewManager.selectTab(0)
            }
        }

        if (headlessFallback) {
            eventTracker?.recordEvent(
                executionId = currentExecutionId,
                profileId = profile.id,
                eventType = ExecutionEventType.WEBVIEW_INITIALIZED,
                message = "WebView provider not installed; running in headless HTTP fallback mode"
            )
            _engineState.value = _engineState.value.copy(
                totalTabs = totalTabs,
                isHeadlessHttpMode = true,
                statusMessage = "WebView unavailable; running headless HTTP mode ($totalTabs virtual tabs)..."
            )
            runHeadlessHttpLoop(profile, urls, totalTabs)
            return
        }

        _engineState.value = _engineState.value.copy(
            totalTabs = totalTabs,
            statusMessage = "All $totalTabs tabs loaded. Starting ${profile.executionMode.displayName}..."
        )

        // Step 2: Main execution loop
        var currentTab = 0
        while (scope.isActive) {
            // Check memory condition
            if (resourceManager.isMemoryCriticallyLow()) {
                _engineState.value = _engineState.value.copy(
                    statusMessage = "Memory low (<150MB). Pausing briefly for GC..."
                )
                System.gc()
                delay(5000)
                continue
            }

            // Check pause condition
            while (isPaused && scope.isActive) {
                delay(500)
            }

            if (!scope.isActive) break

            // Execute according to mode
            when (profile.executionMode) {
                ExecutionMode.SIMPLE_SCROLL_REFRESH -> {
                    executeSimpleScrollRefresh(profile, currentTab)
                }
                ExecutionMode.DEEP_SCROLL -> {
                    executeDeepScroll(profile, currentTab)
                }
                ExecutionMode.AUTO_HUMAN_BEHAVIOUR -> {
                    withContext(Dispatchers.Main) {
                        webViewManager.executeJavaScript(
                            currentTab,
                            "(function(){var s=window.__autoBotScrolls||0;var c=window.__autoBotClicks||0;window.__autoBotScrolls=0;window.__autoBotClicks=0;return s+','+c;})();"
                        ) { res ->
                            val cleaned = res?.trim('"') ?: ""
                            val parts = cleaned.split(",")
                            val s = parts.getOrNull(0)?.toIntOrNull() ?: 0
                            val c = parts.getOrNull(1)?.toIntOrNull() ?: 0
                            if (s > 0 || c > 0) {
                                totalScrollsExecuted += s
                                totalClicksExecuted += c
                                _engineState.value = _engineState.value.copy(
                                    totalScrolls = totalScrollsExecuted,
                                    totalClicks = totalClicksExecuted
                                )
                            }
                        }
                    }
                    delay(1000L)
                }
                ExecutionMode.TAB_SWITCHING -> {
                    executeTabSwitching(profile, currentTab)
                    currentTab = (currentTab + 1) % _engineState.value.totalTabs.coerceAtLeast(1)
                }
                ExecutionMode.CUSTOM_JAVASCRIPT -> {
                    executeSandboxedJavaScript(profile, currentTab)
                }
            }

            if (profile.executionMode != ExecutionMode.TAB_SWITCHING) {
                val dynamicTotal = _engineState.value.totalTabs.coerceAtLeast(1)
                currentTab = (currentTab + 1) % dynamicTotal
            }
            totalActionsExecuted++
            totalTasksExecuted++
            _engineState.value = _engineState.value.copy(
                totalActions = totalActionsExecuted,
                totalScrolls = totalScrollsExecuted,
                totalClicks = totalClicksExecuted,
                totalTasksDone = totalTasksExecuted,
                activeTabIndex = currentTab
            )
        }
    }

    private suspend fun runHeadlessHttpLoop(
        profile: AutomationProfile,
        urls: List<String>,
        totalTabs: Int
    ) {
        var currentTab = 0
        while (scope.isActive) {
            if (resourceManager.isMemoryCriticallyLow()) {
                _engineState.value = _engineState.value.copy(
                    statusMessage = "Memory low (<150MB). Pausing briefly for GC..."
                )
                System.gc()
                delay(5000)
                continue
            }

            while (isPaused && scope.isActive) {
                delay(500)
            }
            if (!scope.isActive) break

            val targetUrl = urls[currentTab % urls.size]
            val resultLabel = executeHeadlessHttpVisit(targetUrl, profile)
            totalActionsExecuted++
            totalTasksExecuted++
            _engineState.value = _engineState.value.copy(
                totalActions = totalActionsExecuted,
                totalScrolls = totalScrollsExecuted,
                totalClicks = totalClicksExecuted,
                totalTasksDone = totalTasksExecuted,
                activeTabIndex = currentTab,
                statusMessage = "Headless HTTP Tab $currentTab: $resultLabel"
            )

            val refreshDelayMs = IntervalCalculator.getNextRefreshDelayMs(
                profile.refreshIntervalSec,
                profile.randomizeIntervals,
                profile.minRefreshIntervalSec,
                profile.maxRefreshIntervalSec
            )
            delay(refreshDelayMs.coerceAtLeast(1000L))
            currentTab = (currentTab + 1) % totalTabs
        }
    }

    private fun randomWebViewUserAgent(profile: AutomationProfile): String? =
        profile.userAgent?.takeIf { it.isNotBlank() } ?: DeviceCatalog.random(profile.deviceCategory).userAgent

    private suspend fun executeHeadlessHttpVisit(url: String, profile: AutomationProfile): String =
        withContext(Dispatchers.IO) {
            try {
                val activeProxy = activeVerifiedProxy ?: proxyExecutionCoordinator?.activeProxy?.value
                val clientBuilder = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)

                if (activeProxy != null) {
                    val proxyType = if (activeProxy.protocol == com.autopilot.android.domain.model.proxy.ProxyProtocol.SOCKS5) {
                        java.net.Proxy.Type.SOCKS
                    } else {
                        java.net.Proxy.Type.HTTP
                    }
                    clientBuilder.proxy(java.net.Proxy(proxyType, java.net.InetSocketAddress(activeProxy.host, activeProxy.port)))
                    val user = activeProxy.credentials?.username
                    val pass = activeProxy.credentials?.password
                    if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                        clientBuilder.proxyAuthenticator { _, response ->
                            response.request.newBuilder()
                                .header("Proxy-Authorization", okhttp3.Credentials.basic(user, pass))
                                .build()
                        }
                    }
                }

                val ua = profile.userAgent?.takeIf { it.isNotBlank() }
                    ?: DeviceCatalog.random(profile.deviceCategory).userAgent
                val request = okhttp3.Request.Builder()
                    .url(url)
                    .header("User-Agent", ua)
                    .get()
                    .build()

                clientBuilder.build().newCall(request).execute().use { response ->
                    "HTTP ${response.code}"
                }
            } catch (e: Exception) {
                "HTTP Error: ${e.message?.take(60) ?: "request failed"}"
            }
        }

    private suspend fun executeSimpleScrollRefresh(profile: AutomationProfile, tabIndex: Int) {
        val scrollDelayMs = IntervalCalculator.getNextScrollDelayMs(
            profile.scrollIntervalSec,
            profile.randomizeIntervals,
            profile.minScrollIntervalSec,
            profile.maxScrollIntervalSec
        )

        _engineState.value = _engineState.value.copy(
            statusMessage = "Tab $tabIndex: Scrolling (waiting ${scrollDelayMs / 1000}s)..."
        )
        delay(scrollDelayMs)

        withContext(Dispatchers.Main) {
            webViewManager.performScrollBy(tabIndex, 400)
        }
        totalScrollsExecuted++
        _engineState.value = _engineState.value.copy(totalScrolls = totalScrollsExecuted)

        val refreshDelayMs = IntervalCalculator.getNextRefreshDelayMs(
            profile.refreshIntervalSec,
            profile.randomizeIntervals,
            profile.minRefreshIntervalSec,
            profile.maxRefreshIntervalSec
        )

        _engineState.value = _engineState.value.copy(
            statusMessage = "Tab $tabIndex: Refreshing in ${refreshDelayMs / 1000}s..."
        )
        delay(refreshDelayMs)

        withContext(Dispatchers.Main) {
            webViewManager.reloadTab(tabIndex, randomWebViewUserAgent(profile))
        }
    }

    private suspend fun executeDeepScroll(profile: AutomationProfile, tabIndex: Int) {
        val scrollIntervalMs = 2000L
        for (step in 1..5) {
            if (isPaused || !scope.isActive) break

            withContext(Dispatchers.Main) {
                webViewManager.performScrollBy(tabIndex, 600)
                webViewManager.evaluateScrollDepth(tabIndex) { depth ->
                    _engineState.value = _engineState.value.copy(
                        statusMessage = "Tab $tabIndex: Deep Scroll Depth $depth%"
                    )
                }
            }
            totalScrollsExecuted++
            _engineState.value = _engineState.value.copy(totalScrolls = totalScrollsExecuted)
            delay(scrollIntervalMs)
        }

        val refreshDelayMs = IntervalCalculator.getNextRefreshDelayMs(
            profile.refreshIntervalSec,
            profile.randomizeIntervals,
            profile.minRefreshIntervalSec,
            profile.maxRefreshIntervalSec
        )
        delay(refreshDelayMs)
        withContext(Dispatchers.Main) {
            webViewManager.reloadTab(tabIndex, randomWebViewUserAgent(profile))
        }
    }

    private suspend fun executeTabSwitching(profile: AutomationProfile, tabIndex: Int) {
        withContext(Dispatchers.Main) {
            webViewManager.selectTab(tabIndex)
            webViewManager.performScrollBy(tabIndex, 300)
        }
        totalScrollsExecuted++
        _engineState.value = _engineState.value.copy(totalScrolls = totalScrollsExecuted)

        val switchDelayMs = IntervalCalculator.getNextScrollDelayMs(
            profile.scrollIntervalSec,
            profile.randomizeIntervals,
            profile.minScrollIntervalSec,
            profile.maxScrollIntervalSec
        )

        _engineState.value = _engineState.value.copy(
            activeTabIndex = tabIndex,
            statusMessage = "Active: Tab ${tabIndex + 1} of ${profile.tabCount} (next switch in ${switchDelayMs / 1000}s)"
        )

        delay(switchDelayMs)
    }

    private suspend fun executeSandboxedJavaScript(profile: AutomationProfile, tabIndex: Int) {
        val script = profile.customScript
        if (script.isNullOrBlank()) {
            _engineState.value = _engineState.value.copy(
                statusMessage = "No custom script provided. Scrolling..."
            )
            executeSimpleScrollRefresh(profile, tabIndex)
            return
        }

        val currentState = webViewManager.getTabState(tabIndex)
        val currentUrl = currentState?.currentUrl ?: ""

        if (profile.allowedDomains.isNotEmpty() && !UrlValidator.isDomainAllowed(currentUrl, profile.allowedDomains)) {
            _engineState.value = _engineState.value.copy(
                statusMessage = "Script execution blocked: Domain not in allowed domains list ($currentUrl)"
            )
            delay(3000)
            return
        }

        _engineState.value = _engineState.value.copy(
            statusMessage = "Executing JavaScript on Tab $tabIndex (${script.length} chars)..."
        )

        val timeoutMs = (profile.timeoutSeconds.coerceAtLeast(60) * 1000L)
        try {
            withTimeout(timeoutMs) {
                withContext(Dispatchers.Main) {
                    webViewManager.executeJavaScript(tabIndex, script) { result ->
                        val clean = result?.trim('"', ' ', '\n', '\r')
                        val status = when {
                            clean.isNullOrBlank() || clean == "null" || clean == "undefined" ->
                                "Script executed successfully on Tab ${tabIndex + 1}"
                            clean.length > 60 ->
                                "Tab ${tabIndex + 1}: ${clean.take(60)}..."
                            else ->
                                "Tab ${tabIndex + 1}: $clean"
                        }
                        _engineState.value = _engineState.value.copy(
                            statusMessage = status
                        )
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            _engineState.value = _engineState.value.copy(
                errorMessage = "Script execution timed out (>${timeoutMs / 1000}s) on Tab $tabIndex"
            )
        }

        val delayMs = IntervalCalculator.getNextScrollDelayMs(
            profile.scrollIntervalSec,
            profile.randomizeIntervals,
            profile.minScrollIntervalSec,
            profile.maxScrollIntervalSec
        )
        delay(delayMs)
    }

    private suspend fun recordSessionHistory(status: ProfileStatus) {
        val prof = activeProfile ?: return
        val duration = (System.currentTimeMillis() - startTimeMillis) / 1000
        val historyItem = ExecutionHistoryItem(
            id = currentExecutionId,
            profileId = prof.id,
            profileName = if (activeProfilesList.size > 1) "Multi-Run (${activeProfilesList.size} Profiles)" else prof.name,
            startedAt = startTimeMillis,
            endedAt = System.currentTimeMillis(),
            durationSeconds = duration,
            totalActions = totalActionsExecuted,
            status = status,
            errorMessage = _engineState.value.errorMessage
        )
        historyRepository.recordSession(historyItem)
    }
}
