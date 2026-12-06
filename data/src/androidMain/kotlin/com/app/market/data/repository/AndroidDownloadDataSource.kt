package com.app.market.data.repository

import android.content.pm.PackageInstaller
import com.app.market.data.download.PlatformDownloadDataSource
import com.app.market.data.install.DeltaFallbackBus
import com.app.market.data.install.InstalledApk
import com.app.market.data.install.RemotePackageDownloader
import com.app.market.data.install.platform.InstallResultHandler
import com.app.market.data.install.platform.InstallTaskLauncher
import com.app.market.data.install.platform.InstallTaskProcessor
import com.app.market.data.install.platform.SavedPackageInstallLauncher
import com.app.market.data.install.storage.ArtifactStagingStore
import com.app.market.data.install.storage.MediaStorePackageStore
import com.app.market.data.install.task.InstallTaskRecord
import com.app.market.data.install.task.InstallTaskStore
import com.app.market.data.platform.debugLog
import com.app.market.domain.model.download.DownloadMeta
import com.app.market.domain.model.download.DownloadPart
import com.app.market.domain.model.download.DownloadPhase
import com.app.market.domain.model.download.DownloadState
import com.app.market.domain.model.download.DownloadTaskKey
import com.app.market.domain.model.download.taskKey
import com.app.market.domain.model.install.DeltaFallback
import com.app.market.domain.model.install.InstallArtifact
import com.app.market.domain.model.install.InstallEvent
import com.app.market.domain.model.install.InstallFailureCode
import com.app.market.domain.model.install.InstallRequest
import com.app.market.domain.model.install.InstallSource
import com.app.market.domain.model.install.InstallUserAction
import com.app.market.domain.model.installer.InstallerMode
import com.app.market.domain.repository.InstallRepository
import com.app.market.domain.repository.InstallerPreferencesRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class AndroidDownloadDataSource(
    private val tasks: InstallTaskStore,
    private val installer: InstallRepository,
    private val downloader: RemotePackageDownloader,
    private val packageStore: MediaStorePackageStore,
    private val staging: ArtifactStagingStore,
    private val preferences: InstallerPreferencesRepository,
    private val packages: PackageRepositoryImpl,
    private val launcher: InstallTaskLauncher,
    private val deltaFallbackBus: DeltaFallbackBus,
    private val scope: CoroutineScope,
) : PlatformDownloadDataSource, InstallTaskProcessor, InstallResultHandler, SavedPackageInstallLauncher {
    private val mutableStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    override val states: StateFlow<Map<String, DownloadState>> = mutableStates.asStateFlow()
    private val mutableTaskStates = MutableStateFlow<Map<DownloadTaskKey, DownloadState>>(emptyMap())
    override val taskStates: StateFlow<Map<DownloadTaskKey, DownloadState>> = mutableTaskStates.asStateFlow()

    private val mutableInstalledPackages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val installedPackages: SharedFlow<String> = mutableInstalledPackages.asSharedFlow()
    override val deltaFallbacks: SharedFlow<DeltaFallback> = deltaFallbackBus.events

    private val mutablePendingUserAction = MutableStateFlow<InstallUserAction?>(null)
    override val pendingUserAction: StateFlow<InstallUserAction?> = mutablePendingUserAction.asStateFlow()

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val lifecycleMutex = Mutex()
    private val restored = CompletableDeferred<Unit>()
    private val downloadSlots = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    init {
        scope.launch {
            try {
                restoreTasks()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // 恢复失败只降级为空任务列表，绝不能阻断后续下载/安装能力
                debugLog("InstallTask") { "Task restore failed: ${error.stackTraceToString()}" }
            } finally {
                restored.complete(Unit)
            }
        }
    }

    override fun start(meta: DownloadMeta, installAfterDownload: Boolean) {
        scope.launch {
            restored.await()
            val saveToDownloads = !installAfterDownload ||
                    runCatching { preferences.saveToDownloads() }.getOrDefault(false)
            val deltaUpdateEnabled = runCatching {
                preferences.deltaUpdateEnabled()
            }.getOrDefault(false)
            val record = lifecycleMutex.withLock {
                val taskKey = meta.taskKey
                val existing = tasks.all().filter { it.taskKey == taskKey }
                if (existing.any { it.phase in ActivePhases }) return@withLock null
                // 暂停/失败的同版本任务保留原 id，复用暂存数据实现断点续传；其余记录清掉
                val resumable = existing.lastOrNull {
                    it.phase in ResumablePhases
                }
                existing.forEach { stale ->
                    if (stale.id == resumable?.id) return@forEach
                    tasks.remove(stale.id)
                    staging.clear(stale.id)
                    removePublishedState(stale)
                }

                val id = resumable?.id ?: UUID.randomUUID().toString()
                InstallTaskRecord(
                    id = id,
                    appId = meta.appId,
                    request = meta.toInstallRequest(id, saveToDownloads, deltaUpdateEnabled),
                    installAfterDownload = installAfterDownload,
                    progress = resumable?.progress,
                ).also {
                    tasks.put(it)
                    publishState(it)
                }
            } ?: return@launch
            launchTask(record)
        }
    }

    override suspend fun resume(taskKey: DownloadTaskKey, refreshedMeta: DownloadMeta?): Boolean {
        restored.await()
        val record = lifecycleMutex.withLock {
            val original = tasks.all().lastOrNull { it.taskKey == taskKey } ?: return false
            if (original.phase !in ResumablePhases) return false
            val request = refreshedMeta?.takeIf {
                original.installAfterDownload &&
                        it.taskKey == taskKey && it.source == original.request.marketSource &&
                        original.request.sourceSavedPackageId == null &&
                        original.request.artifacts.none { artifact -> artifact.source is InstallSource.Delta }
            }?.toInstallRequest(original.id, original.request.saveToDownloads, deltaUpdateEnabled = false)
                ?: original.request
            original.copy(
                request = request,
                phase = DownloadPhase.QUEUED,
                sessionId = null,
                externalInstallerPackage = null,
                errorMessage = "",
                installStartedAt = null,
            ).also {
                tasks.put(it)
                publishState(it)
            }
        }
        launchTask(record)
        return true
    }

    override fun install(packageName: String) {
        scope.launch {
            restored.await()
            val current = mutableStates.value[packageName] ?: return@launch
            val savedId = current.savedPackageId ?: return@launch
            runCatching { enqueueSavedPackage(savedId, current.appId, propagateLaunchFailure = false) }
                .onFailure { error ->
                    val message = error.message ?: "Saved package is unavailable"
                    publishFailureAction(InstallFailureCode.STORAGE, message)
                    mutableStates.update { states ->
                        states + (packageName to current.copy(
                            phase = DownloadPhase.FAILED,
                            savedPackageId = null,
                            errorMessage = message,
                        ))
                    }
                    runCatching {
                        tasks.all()
                            .filter { it.request.packageName == packageName }
                            .forEach { record ->
                                tasks.update(record.id) {
                                    it.copy(
                                        phase = DownloadPhase.FAILED,
                                        errorMessage = message,
                                    )
                                }
                            }
                    }.onFailure { persistenceError ->
                        debugLog("InstallTask") { "Unable to persist saved package failure: $persistenceError" }
                    }
                }
        }
    }

    override suspend fun installSavedPackage(savedPackageId: String) {
        restored.await()
        try {
            enqueueSavedPackage(savedPackageId, appId = null, propagateLaunchFailure = true)
        } catch (error: Throwable) {
            publishFailureAction(
                InstallFailureCode.STORAGE,
                error.message ?: "Saved package is unavailable",
            )
            throw error
        }
    }

    override fun cancel(packageName: String) {
        scope.launch {
            restored.await()
            val record = tasks.all().lastOrNull {
                it.request.packageName == packageName && it.phase !in setOf(DownloadPhase.DOWNLOADED, DownloadPhase.FAILED)
            } ?: return@launch
            pauseTask(record.id)
        }
    }

    override fun cancel(packageName: String, versionCode: Long) {
        scope.launch {
            restored.await()
            val record = tasks.all().lastOrNull {
                it.request.packageName == packageName &&
                        it.request.versionCode == versionCode &&
                        it.phase !in setOf(DownloadPhase.DOWNLOADED, DownloadPhase.FAILED)
            } ?: return@launch
            pauseTask(record.id)
        }
    }

    override fun clear(packageName: String) {
        scope.launch {
            restored.await()
            val records = tasks.all().filter { it.request.packageName == packageName }
            records.forEach { record ->
                activeJobs[record.id]?.cancel()
                installer.cancel(record.id)
                tasks.remove(record.id)
                staging.clear(record.id)
            }
            val savedIds = buildSet {
                mutableStates.value[packageName]?.savedPackageId?.let(::add)
                records.mapNotNullTo(this) { it.savedPackageId }
            }
            savedIds.forEach { packageStore.delete(it) }
            mutableStates.update { it - packageName }
            mutableTaskStates.update { states -> states.filterKeys { it.packageName != packageName } }
        }
    }

    override fun consumePendingUserAction() {
        mutablePendingUserAction.value = null
    }

    override suspend fun process(taskId: String) {
        restored.await()
        val job = currentCoroutineContext().job
        // 暂停后立刻恢复时旧任务可能还在收尾：等它完全退出再接管，避免状态互相覆盖
        while (true) {
            val previous = activeJobs.putIfAbsent(taskId, job) ?: break
            if (previous === job) break
            previous.cancel()
            previous.join()
            activeJobs.remove(taskId, previous)
        }
        val record = tasks.get(taskId) ?: run {
            activeJobs.remove(taskId)
            return
        }
        try {
            // 「全部更新」会一次拉起几十个任务，不限并发会切碎带宽并塞满暂存区
            val needsSlot = record.request.artifacts.any { it.source !is InstallSource.Local }
            if (needsSlot) {
                updateRecord(taskId) { it.copy(phase = DownloadPhase.QUEUED, errorMessage = "") }
                downloadSlots.acquire()
            }
            try {
                updateRecord(taskId) {
                    it.copy(
                        phase = DownloadPhase.DOWNLOADING,
                        errorMessage = "",
                        installStartedAt = if (record.installAfterDownload) System.currentTimeMillis() else null,
                    )
                }
                val events = if (record.installAfterDownload) {
                    installer.install(record.request)
                } else {
                    downloader.download(record.request)
                }
                events.collect { event ->
                    handleEvent(taskId, record, event)
                }
            } finally {
                if (needsSlot) downloadSlots.release()
            }
            confirmInstall(taskId)
        } catch (error: CancellationException) {
            withContext(NonCancellable) {
                updateRecord(taskId) { it.copy(phase = DownloadPhase.PAUSED) }
            }
            throw error
        } catch (error: Throwable) {
            val message = error.message ?: "Task failed"
            recordFailure(taskId, InstallFailureCode.UNKNOWN, message) {
                it.copy(
                    phase = DownloadPhase.FAILED,
                    errorMessage = message,
                )
            }
        } finally {
            activeJobs.remove(taskId, job)
        }
    }

    override suspend fun onUnhandledFailure(taskId: String, error: Throwable) {
        if (error is CancellationException) return
        val message = error.message ?: "Installation failed"
        recordFailure(taskId, InstallFailureCode.UNKNOWN, message) {
            it.copy(
                phase = DownloadPhase.FAILED,
                errorMessage = message,
            )
        }
    }

    override fun cancelTask(taskId: String) {
        scope.launch {
            restored.await()
            pauseTask(taskId)
        }
    }

    override suspend fun onPendingUserAction(taskId: String, sessionId: Int): Boolean {
        restored.await()
        return lifecycleMutex.withLock {
            val record = tasks.get(taskId) ?: return@withLock false
            if (!record.acceptsSession(sessionId)) return@withLock false
            updateRecord(taskId) { it.copy(phase = DownloadPhase.AWAITING_USER_ACTION) }
            true
        }
    }

    override suspend fun onResult(
        taskId: String,
        sessionId: Int,
        status: Int,
        message: String?,
        onUserAborted: () -> Unit,
    ) {
        restored.await()
        if (status == PackageInstaller.STATUS_SUCCESS) {
            val record = tasks.get(taskId)?.takeIf { it.acceptsSession(sessionId) } ?: return
            val packageName = record.request.packageName
            packages.onPackageChanged(packageName, installed = true)
            if (completeInstall(taskId, installed = null, sessionId = sessionId)) {
                mutableInstalledPackages.emit(packageName)
            }
            return
        }

        lifecycleMutex.withLock {
            val record = tasks.get(taskId)?.takeIf { it.acceptsSession(sessionId) } ?: return@withLock
            val failureMessage = message ?: "Installation failed ($status)"
            val shouldShowFailure = status != PackageInstaller.STATUS_FAILURE_ABORTED
            if (!shouldShowFailure) onUserAborted()
            recordFailure(
                taskId = taskId,
                code = if (shouldShowFailure) InstallFailureCode.SESSION else InstallFailureCode.CANCELLED,
                message = failureMessage,
            ) {
                it.copy(
                    phase = if (record.savedPackageId != null) DownloadPhase.DOWNLOADED else DownloadPhase.FAILED,
                    sessionId = null,
                    errorMessage = failureMessage,
                )
            }
        }
    }

    private fun InstallTaskRecord.acceptsSession(sessionId: Int): Boolean =
        this.sessionId == sessionId && phase in PendingResultPhases

    override suspend fun onPackageChanged(packageName: String) {
        restored.await()
        val pending = tasks.all().filter { record ->
            record.request.packageName == packageName &&
                    record.phase in PendingResultPhases
        }
        if (pending.isEmpty()) {
            mutableInstalledPackages.emit(packageName)
            return
        }
        val installed = packages.freshInstalledApk(packageName) ?: return
        var completed = false
        pending.forEach { record ->
            if (completeInstall(record.id, installed)) completed = true
        }
        if (completed) mutableInstalledPackages.emit(packageName)
    }

    override fun reconcilePendingInstalls() {
        scope.launch {
            restored.await()
            tasks.all().filter { it.phase in PendingResultPhases }.forEach { confirmInstalled(it) }
            packageStore.retryPendingCleanup()
        }
    }

    private suspend fun completeInstall(
        taskId: String,
        installed: InstalledApk?,
        sessionId: Int? = null,
    ): Boolean =
        lifecycleMutex.withLock {
            val record = tasks.get(taskId) ?: return@withLock false
            if (sessionId != null && !record.acceptsSession(sessionId)) return@withLock false
            if (installed != null && !record.matchesInstall(installed)) return@withLock false
            if (!record.request.saveToDownloads) {
                val savedId = record.savedPackageId ?: record.request.sourceSavedPackageId
                if (savedId != null) {
                    try {
                        packageStore.deleteAfterInstall(savedId)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        debugLog("InstallTask") { "Unable to delete APK for ${record.request.packageName}: $error" }
                    }
                }
            }
            tasks.remove(taskId)
            staging.clear(taskId)
            removePublishedState(record)
            true
        }

    private fun InstallTaskRecord.matchesInstall(installed: InstalledApk): Boolean =
        phase in PendingResultPhases &&
                installed.matchesInstall(request.versionCode, installStartedAt ?: modifiedAt)

    private suspend fun confirmInstalled(record: InstallTaskRecord): Boolean {
        val packageName = record.request.packageName
        val installed = packages.freshInstalledApk(packageName) ?: return false
        if (!record.matchesInstall(installed)) return false
        packages.onPackageChanged(packageName, installed = true)
        if (completeInstall(record.id, installed)) mutableInstalledPackages.emit(packageName)
        return true
    }

    /** 安装回执和广播可能被 ROM 压制，主动检查实际安装状态。 */
    private suspend fun confirmInstall(taskId: String) {
        val record = tasks.get(taskId) ?: return
        if (record.phase !in PendingResultPhases) return
        // 特权模式无需用户交互，很快就该有结果；标准模式要留出系统确认弹窗的时间
        val timeout = if (preferences.mode() in PrivilegedModes) {
            PRIVILEGED_CONFIRM_TIMEOUT_MS
        } else {
            STANDARD_CONFIRM_TIMEOUT_MS
        }
        var elapsed = 0L
        while (elapsed < timeout) {
            val current = tasks.get(taskId) ?: return
            if (current.phase in PendingResultPhases && confirmInstalled(current)) return
            // 等待用户确认时交由安装广播、应用返回前台或下次启动复查。
            if (current.phase != DownloadPhase.INSTALLING) return
            delay(INSTALL_CONFIRM_INTERVAL_MS)
            elapsed += INSTALL_CONFIRM_INTERVAL_MS
        }
        timeOutInstall(taskId, "安装结果未回传，请重试")
    }

    /** 无回执的 INSTALLING / AWAITING_USER_ACTION 收敛回可操作相位：有本地包退回 DOWNLOADED，否则判失败。 */
    private suspend fun timeOutInstall(taskId: String, message: String) {
        val record = tasks.get(taskId) ?: return
        if (record.phase !in PendingResultPhases) return
        debugLog("InstallTask") { "No install result for ${record.request.packageName}, releasing $taskId" }
        updateRecord(taskId) {
            it.copy(
                phase = if (it.savedPackageId != null) DownloadPhase.DOWNLOADED else DownloadPhase.FAILED,
                externalInstallerPackage = null,
                errorMessage = message,
            )
        }
    }

    private suspend fun handleEvent(taskId: String, original: InstallTaskRecord, event: InstallEvent) {
        when (event) {
            InstallEvent.Preparing -> updateRecord(taskId) { it.copy(phase = DownloadPhase.QUEUED) }
            is InstallEvent.Progress -> {
                val percent = if (event.total > 0L) {
                    ((event.completed * 100L) / event.total).coerceIn(0L, 100L).toInt()
                } else {
                    null
                }
                val current = mutableTaskStates.value[original.taskKey] ?: original.toDownloadState()
                if (current.progress != percent || current.phase != DownloadPhase.DOWNLOADING) {
                    publishTransientState(
                        current.copy(
                            progress = percent,
                            phase = DownloadPhase.DOWNLOADING,
                        )
                    )
                }
            }

            is InstallEvent.Downloaded -> updateRecord(taskId) {
                it.copy(
                    phase = DownloadPhase.DOWNLOADED,
                    progress = 100,
                    savedPackageId = event.savedPackageId,
                )
            }

            is InstallEvent.SessionReady -> {
                val recorded = lifecycleMutex.withLock {
                    val current = tasks.get(taskId) ?: return@withLock false
                    if (current.phase != DownloadPhase.DOWNLOADING &&
                        current.phase != DownloadPhase.QUEUED
                    ) return@withLock false
                    updateRecord(taskId, persistImmediately = true) {
                        it.copy(
                            phase = DownloadPhase.INSTALLING,
                            progress = 100,
                            sessionId = event.sessionId,
                            savedPackageId = event.savedPackageId ?: it.savedPackageId,
                        )
                    } != null
                }
                event.recorded.complete(recorded)
            }

            is InstallEvent.Committed -> Unit
            is InstallEvent.ExternalInstallerPrepared -> updateRecord(taskId) {
                it.copy(
                    phase = DownloadPhase.INSTALLING,
                    progress = 100,
                    savedPackageId = event.savedPackageId,
                    externalInstallerPackage = event.installerPackageName,
                )
            }

            is InstallEvent.ExternalInstallerLaunched -> updateRecord(taskId) {
                it.copy(
                    phase = DownloadPhase.AWAITING_USER_ACTION,
                    progress = 100,
                    savedPackageId = event.savedPackageId,
                    externalInstallerPackage = event.installerPackageName,
                )
            }

            is InstallEvent.Failed -> recordFailure(taskId, event.code, event.message) {
                it.copy(
                    phase = if (it.savedPackageId != null) DownloadPhase.DOWNLOADED else DownloadPhase.FAILED,
                    externalInstallerPackage = null,
                    errorMessage = event.message,
                )
            }
        }
    }

    private suspend fun updateRecord(
        taskId: String,
        persistImmediately: Boolean = false,
        transform: (InstallTaskRecord) -> InstallTaskRecord,
    ): InstallTaskRecord? {
        val updated = tasks.update(taskId, persistImmediately, transform) ?: return null
        publishState(updated)
        return updated
    }

    private fun publishState(record: InstallTaskRecord) {
        publishTransientState(record.toDownloadState())
    }

    private fun publishTransientState(state: DownloadState) {
        mutableTaskStates.update { states -> states + (state.taskKey to state) }
        mutableStates.update { states ->
            states + (state.packageName to state)
        }
    }

    private fun removePublishedState(record: InstallTaskRecord) {
        val key = record.taskKey
        mutableTaskStates.update { it - key }
        val replacement = mutableTaskStates.value.values.lastOrNull { it.packageName == key.packageName }
        mutableStates.update { states ->
            if (replacement == null) states - key.packageName
            else states + (key.packageName to replacement)
        }
    }

    private suspend fun launchTask(record: InstallTaskRecord, propagateFailure: Boolean = false) {
        try {
            launcher.start(record.id)
        } catch (error: Throwable) {
            val message = error.message ?: "Unable to start installer service"
            recordFailure(record.id, InstallFailureCode.UNKNOWN, message) {
                it.copy(
                    phase = DownloadPhase.FAILED,
                    errorMessage = message,
                )
            }
            if (propagateFailure) throw error
        }
    }

    private suspend fun enqueueSavedPackage(
        savedPackageId: String,
        appId: Long?,
        propagateLaunchFailure: Boolean,
    ) {
        val record = lifecycleMutex.withLock {
            val saved = packageStore.get(savedPackageId) ?: error("Saved package is unavailable")
            val existing = tasks.all().filter { it.request.packageName == saved.packageName }
            check(existing.none { it.phase in ActivePhases }) {
                "An installation for ${saved.displayName} is already active"
            }
            existing.forEach {
                tasks.remove(it.id)
                staging.clear(it.id)
                removePublishedState(it)
            }

            val id = UUID.randomUUID().toString()
            val request = InstallRequest(
                id = id,
                packageName = saved.packageName,
                displayName = saved.displayName,
                versionName = saved.versionName,
                versionCode = saved.versionCode,
                icon = saved.icon,
                artifacts = saved.artifacts.mapIndexed { index, artifact ->
                    InstallArtifact(
                        name = sessionName(index, artifact.fileName, "split"),
                        source = InstallSource.Local(artifact.uri),
                        size = artifact.size,
                    )
                },
                saveToDownloads = preferences.saveToDownloads(),
                sourceSavedPackageId = savedPackageId,
            )
            InstallTaskRecord(
                id = id,
                appId = appId ?: mutableStates.value[saved.packageName]?.appId ?: 0L,
                request = request,
                installAfterDownload = true,
                savedPackageId = savedPackageId,
            ).also {
                tasks.put(it)
                publishState(it)
            }
        }
        launchTask(record, propagateLaunchFailure)
    }

    private suspend fun pauseTask(taskId: String) {
        activeJobs[taskId]?.cancel()
        installer.cancel(taskId)
        updateRecord(taskId) { record ->
            if (record.phase == DownloadPhase.AWAITING_USER_ACTION && record.savedPackageId != null) {
                record.copy(
                    phase = DownloadPhase.DOWNLOADED,
                    externalInstallerPackage = null,
                    errorMessage = "",
                )
            } else {
                record.copy(phase = DownloadPhase.PAUSED)
            }
        }
    }

    private suspend fun restoreTasks() {
        packageStore.retryPendingCleanup()
        val records = tasks.all()
        if (records.isEmpty()) {
            staging.retainOnly(emptyList())
            reclaimSessions(emptyList())
            return
        }
        records.forEach { original ->
            if (original.phase in PendingResultPhases && confirmInstalled(original)) return@forEach
            var record = if (original.phase in setOf(DownloadPhase.QUEUED, DownloadPhase.DOWNLOADING)) {
                tasks.update(original.id) { it.copy(phase = DownloadPhase.PAUSED) } ?: original
            } else {
                original
            }
            // 长期无进展说明回执已丢；留着会拦下用户的所有后续操作
            if (record.phase in PendingResultPhases &&
                System.currentTimeMillis() - record.modifiedAt > STALE_INSTALL_AGE_MS
            ) {
                timeOutInstall(record.id, "安装结果未回传，请重试")
                record = tasks.get(record.id) ?: record
            }
            if (record.phase == DownloadPhase.DOWNLOADED &&
                (record.savedPackageId == null || packageStore.get(record.savedPackageId) == null)
            ) {
                record = tasks.update(record.id) {
                    it.copy(
                        phase = DownloadPhase.FAILED,
                        savedPackageId = null,
                        errorMessage = "Saved package is unavailable",
                    )
                } ?: record
            }
            publishState(record)
        }
        val surviving = tasks.all()
        staging.retainOnly(surviving.map { it.id })
        reclaimSessions(surviving)
        runCatching { packageStore.sweepOrphans() }
            .onFailure { error -> debugLog("InstallTask") { "Saved package sweep failed: $error" } }
    }

    private suspend fun reclaimSessions(records: List<InstallTaskRecord>) {
        val retained = records.asSequence()
            .filter { it.phase in PendingResultPhases }
            .mapNotNull { it.sessionId }
            .toSet()
        runCatching { installer.reclaimSessions(retained) }
            .onFailure { error -> debugLog("InstallTask") { "Session reclaim failed: $error" } }
    }

    private fun publishFailureAction(code: InstallFailureCode, message: String) {
        if (code == InstallFailureCode.CANCELLED) return
        val action = userAction(code, message)
        mutablePendingUserAction.update { current ->
            when {
                action == InstallUserAction.GrantUnknownSourcesPermission -> action
                current == InstallUserAction.GrantUnknownSourcesPermission -> current
                else -> action
            }
        }
    }

    private suspend fun recordFailure(
        taskId: String,
        code: InstallFailureCode,
        message: String,
        transform: (InstallTaskRecord) -> InstallTaskRecord,
    ) {
        publishFailureAction(code, message)
        runCatching { updateRecord(taskId, transform = transform) }
            .onFailure { error -> debugLog("InstallTask") { "Unable to persist failure for $taskId: $error" } }
    }

    private fun userAction(code: InstallFailureCode, message: String): InstallUserAction =
        if (
            code == InstallFailureCode.UNKNOWN_SOURCES_PERMISSION ||
            message.contains("install unknown apps", ignoreCase = true)
        ) {
            InstallUserAction.GrantUnknownSourcesPermission
        } else {
            InstallUserAction.InstallationFailed(message.ifBlank { "Installation failed" })
        }

    private fun InstallTaskRecord.toDownloadState(): DownloadState = DownloadState(
        appId = appId,
        packageName = request.packageName,
        displayName = request.displayName,
        progress = progress,
        phase = phase,
        savedPackageId = savedPackageId,
        errorMessage = errorMessage,
        icon = request.icon,
        versionName = request.versionName,
        versionCode = request.versionCode,
        source = request.marketSource,
        installAfterDownload = installAfterDownload,
    )

    private fun DownloadMeta.toInstallRequest(
        id: String,
        saveToDownloads: Boolean,
        deltaUpdateEnabled: Boolean,
    ): InstallRequest {
        val resolvedParts = parts.takeIf { it.isNotEmpty() }
            ?: listOf(DownloadPart("base", "base", url, size))
        val baseApk = File(installedBaseApkPath)
        val canUseDelta = deltaUpdateEnabled &&
                resolvedParts.size == 1 &&
                baseApk.isFile &&
                baseApk.canRead()
        return InstallRequest(
            id = id,
            packageName = packageName,
            displayName = displayName,
            versionName = versionName,
            versionCode = versionCode,
            icon = icon,
            marketSource = source,
            artifacts = resolvedParts.mapIndexed { index, part ->
                val fullSource = InstallSource.Remote(part.url, requestHeaders)
                val patch = part.patch
                InstallArtifact(
                    name = sessionName(index, part.name, part.type),
                    source = if (canUseDelta && patch != null) {
                        InstallSource.Delta(
                            full = fullSource,
                            patch = InstallSource.Remote(
                                patch.url,
                                patch.requestHeaders.ifEmpty { requestHeaders },
                            ),
                            patchSize = patch.size,
                            patchChecksum = patch.hash,
                            patchVersion = patch.version,
                            baseApkPath = installedBaseApkPath,
                            patchProtocol = patch.protocol,
                        )
                    } else {
                        fullSource
                    },
                    size = part.size,
                    checksum = part.hash,
                )
            },
            saveToDownloads = saveToDownloads,
        )
    }

    private fun sessionName(index: Int, name: String, type: String): String {
        if (index == 0 && (name.equals("base", true) || type.equals("base", true))) return "base.apk"
        val safe = listOf(name, type)
            .filter { it.isNotBlank() && !it.equals("base", true) }
            .joinToString("_")
            .ifBlank { "split_$index" }
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "${index}_$safe".let { if (it.endsWith(".apk", true)) it else "$it.apk" }
    }

    private val InstallTaskRecord.taskKey: DownloadTaskKey
        get() = DownloadTaskKey(request.packageName, request.versionCode)

    private companion object {
        val ActivePhases = setOf(
            DownloadPhase.QUEUED,
            DownloadPhase.DOWNLOADING,
            DownloadPhase.INSTALLING,
            DownloadPhase.AWAITING_USER_ACTION,
        )
        val ResumablePhases = setOf(DownloadPhase.PAUSED, DownloadPhase.FAILED)
        val PendingResultPhases = setOf(DownloadPhase.INSTALLING, DownloadPhase.AWAITING_USER_ACTION)
        val PrivilegedModes = setOf(InstallerMode.ROOT, InstallerMode.SHIZUKU)
        const val PRIVILEGED_CONFIRM_TIMEOUT_MS = 30_000L
        const val STANDARD_CONFIRM_TIMEOUT_MS = 180_000L
        const val INSTALL_CONFIRM_INTERVAL_MS = 400L
        const val MAX_CONCURRENT_DOWNLOADS = 3
        const val STALE_INSTALL_AGE_MS = 30 * 60 * 1000L
    }
}
