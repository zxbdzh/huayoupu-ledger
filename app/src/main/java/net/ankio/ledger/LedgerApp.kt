package net.ankio.ledger

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import net.ankio.ledger.capture.ChannelSettings
import net.ankio.ledger.ocr.RecognitionSession
import net.ankio.ledger.ocr.OcrClient
import net.ankio.ledger.ocr.CategoryHint
import net.ankio.ledger.ocr.CategoryMemory
import net.ankio.ledger.ocr.VisionAiClient
import net.ankio.ledger.ocr.VisionAiSettings
import net.ankio.ledger.capture.ImageImporter
import androidx.core.content.pm.ShortcutManagerCompat
import net.ankio.ledger.data.*

class LedgerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        recognitionSession
        // 清理 0.5.119/0.5.120 发布过的分享快捷方式，避免撤掉入口后仍留在分享面板
        runCatching { ShortcutManagerCompat.removeAllDynamicShortcuts(this) }
        getSystemService(android.app.NotificationManager::class.java).apply {
            // Remove the previous version's runtime/result channels during upgrade.
            listOf("shake_ledger","capture_repair","capture_feedback").forEach(::deleteNotificationChannel)
        }
        scope.launch {
            try {
                tasks.recoverInterrupted(preserveCurrentSession=true)
                taskRecovery.complete(Unit)
            } catch (error: Throwable) {
                taskRecovery.completeExceptionally(error)
                throw error
            }
            store.readableDatabase
            store.purgeExpiredDeletes().forEach(tasks::deleteForRecord)
            // 周期账在启动时补到今天：长期不开应用也只会一次补完，额度用尽留给下次。
            runCatching { recurring.catchUp() }.onSuccess { written -> if (written > 0) changed() }
            store.pendingDeletion()?.let { deletion ->
                scope.launch {
                    delay((deletion.expiresAt-System.currentTimeMillis()).coerceAtLeast(0)+150)
                    store.purgeExpiredDeletes().forEach(tasks::deleteForRecord);changed()
                }
            }
            for(record in store.merchantLabelRepairCandidates()) {
                val image=store.screenshot(record.id)?:continue
                runCatching {
                    val result=net.ankio.ledger.ocr.LocalRecognitionClient(this@LedgerApp).recognizePrepared(image,
                        receivedAt=record.capture.receivedAt,origin=record.capture.origin)
                    result.bill?.let { store.repairMerchantLabel(record.id,it,result.merchantIcon) }
                }
            }
            // 上次进程在运行中被终止：把未完成的助手轮次标记为已中断。
            runCatching { assistant.sessions.recoverInterrupted() }
            store.discardRejectedDrafts().forEach { (id,message) -> tasks.skipRefundReceipt(id,message) }
            store.discardStandaloneRefundReceipts().forEach { tasks.skipRefundReceipt(it) }
            store.reconcilePendingRefunds().forEach { (from,to) -> tasks.reassignRecord(from,to) }
            store.reconcilePendingDuplicates().forEach { (from,to) ->
                val cents=store.get(to)?.bill?.amountCents
                tasks.reassignRecord(from,to,if(cents==null)"已记账" else "已记账 ¥${net.ankio.ledger.core.Money.display(cents)}")
            }
            screenshots.cleanup();changed();captureQueue.resume()
        }
    }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val taskRecovery = CompletableDeferred<Unit>()
    val revision = MutableStateFlow(0L)
    val store by lazy { LedgerStore(this) }
    val tasks by lazy { RecognitionTasks(this) }
    val screenshots by lazy { ScreenshotStore.get(this) }
    val monthlyBudget by lazy { MonthlyBudget(this) }
    val recurring by lazy { RecurringStore(store) }
    val captureQueue by lazy { net.ankio.ledger.capture.PaymentRecognitionQueue(this) }
    val executionLog by lazy { ExecutionLog(this) }
    val channels by lazy { ChannelSettings(this) }
    val shakeRuntime by lazy { net.ankio.ledger.capture.ShakeRuntime(this) }
    val captureHealth by lazy { net.ankio.ledger.capture.CaptureHealth(this) }
    val recognitionSession by lazy { RecognitionSession(this) }
    val visionSettings by lazy { VisionAiSettings(this) }
    val assistant by lazy { net.ankio.ledger.assistant.AssistantController(this) }
    val visionClient by lazy { VisionAiClient() }
    // 云备份：配置、服务与设置页状态；文件列表和测试结果只保留在内存。
    val cloudBackupSettings by lazy { net.ankio.ledger.backup.CloudBackupSettings(this) }
    val cloudBackup by lazy {
        net.ankio.ledger.backup.CloudBackupService(cloudBackupSettings, store, channels, cacheDir)
    }
    @Volatile var cloudBackupBusy = false
    @Volatile var cloudBackupMessage = ""
    @Volatile var cloudBackupTesting = false
    @Volatile var cloudBackupTestResult = ""
    @Volatile var cloudBackupFiles: List<net.ankio.ledger.backup.CloudFile> = emptyList()
    // 设置页的连通性测试结果；只在内存中保留，重启后清空。
    @Volatile var visionTesting = false
    @Volatile var visionTestResult = ""
    // 助手连接测试与工具探针结果；只在内存中保留。
    @Volatile var assistantTesting = false
    @Volatile var assistantTestResult = ""
    // 识别阶段只读分类建议：商户档案 > 历史统计，合法值由账本下发（含自定义分类）。
    val recognizer by lazy {
        OcrClient(this, categoryMemory = CategoryMemory { merchant, direction ->
            val name = merchant.trim().takeIf { it.isNotEmpty() }
            val key = name?.let(MerchantNames::key)
            val current = key?.let { store.merchantProfile(it, direction) }
            // 当前商户档案优先，其余按最近更新，最多 5 条；只取名称和分类。
            val hints = (listOfNotNull(current) + store.recentProfiles(direction))
                .distinctBy { it.merchantKey }.take(MerchantProfiles.RECENT_LIMIT)
                .map { CategoryHint(it.merchantName, it.category) }
            CategoryMemory.Suggestion(
                memory = current?.category,
                history = name?.let { store.categoryHistory(it, direction) }.orEmpty(),
                categories = store.categoryNames(direction),
                profiles = hints,
            )
        })
    }
    val importer by lazy { ImageImporter(this) }
    val coordinator by lazy { CaptureCoordinator(this) }
    fun changed() { revision.value = System.nanoTime() }
}

val Context.ledger: LedgerApp get() = applicationContext as LedgerApp
