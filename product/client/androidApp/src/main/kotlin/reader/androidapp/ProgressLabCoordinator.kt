package reader.androidapp

import android.content.Context
import java.net.URI
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import reader.core.ReadingProgressContract

internal class ProgressLabCoordinator(
    private val library: LocalLibrary,
    private val outbox: ProgressOutbox,
    private val credentials: ProgressCredentialStore,
    private val noteInbox: ShortNoteInbox? = null,
) : AutoCloseable {
    constructor(context: Context) : this(LocalLibrary(context), ProgressOutbox(context),
        ProgressCredentialStore(context, "sync-lab"), ShortNoteInbox(context))

    init { check(BuildConfig.ENABLE_SYNC_LAB) }

    fun authenticate(scope: ProgressCredentialScope, token: String?) {
        val candidate = token ?: credentials.read(scope) ?: throw UserFacingFailure("没有该会话的本机凭据")
        gateway(scope) { candidate }.validateSession()
        if (token != null) credentials.put(scope, token)
    }

    fun createSample(): LocalDocument {
        val id = UUID.randomUUID().toString()
        val imported = library.stageImport("$SAMPLE_PREFIX$id.txt", false) { sample(id).inputStream() }
        library.processImport(imported) { false }
        return library.documents().single { it.id == imported }
    }

    fun bind(scope: ProgressCredentialScope, document: LocalDocument) {
        requireSample(document)
        gateway(scope).validateSession()
        library.bindReadingProgress(document, document.fingerprint, scope.bindingScope())
    }

    fun previewRemote(scope: ProgressCredentialScope, document: LocalDocument): String {
        requireSample(document)
        val binding = library.readingProgressBinding(document, scope.bindingScope())
            ?: throw UserFacingFailure("请先绑定当前文档版本")
        val remote = gateway(scope)
        remote.validateSession()
        val current = snapshot(remote, ReadingProgressContract.entityId(binding.fingerprint))
        if (library.readingProgressBinding(document, scope.bindingScope()) != binding) {
            throw UserFacingFailure("同步绑定已变化，请重新查看")
        }
        val progress = current.progress ?: return "远端尚无该版本进度；本机阅读位置未改变"
        if (progress.deleted) return "远端版本进度已删除；本机阅读位置未改变"
        if (progress.version != binding.fingerprint) return "远端版本与本机绑定版本不一致；未使用远端进度"
        return "远端进度 ${progress.percent}%（修订 ${progress.revision}）；仅供查看，本机阅读位置未改变"
    }

    fun queue(scope: ProgressCredentialScope, document: LocalDocument, ordinal: Int): ProgressOutboxItem {
        requireSample(document)
        val binding = library.readingProgressBinding(document, scope.bindingScope())
            ?: throw UserFacingFailure("请先绑定当前文档版本")
        val remote = gateway(scope)
        remote.validateSession()
        val draft = library.stageReadingDraft(document, ordinal)
        val preview = library.previewBoundReadingDraft(draft, document, binding)
        val current = snapshot(remote, preview.entityId)
        if (current.progress?.deleted == true) throw UserFacingFailure("远端版本进度已删除；不重新创建")
        if (current.progress != null && current.progress.version != preview.documentVersionHash) {
            throw UserFacingFailure("远端版本与本机副本不一致")
        }
        return outbox.enqueue(scope, binding.id, document.id, preview, current.checkpoint.epoch,
            current.checkpoint.revision, current.progress?.revision ?: 0)
    }

    fun status(scope: ProgressCredentialScope): String {
        val pending = outbox.pending(scope)
        val queued = pending.count { it.status == ProgressOutboxStatus.QUEUED }
        val blocked = pending.count { it.status == ProgressOutboxStatus.BLOCKED }
        return "待发 $queued 条，受阻 $blocked 条；不会自动发送"
    }

    fun pullNotePage(scope: ProgressCredentialScope): String {
        val inbox = requireNotNull(noteInbox) { "SYNC_NOTE_INBOX_UNAVAILABLE" }
        val checkpoint = inbox.pullNext(scope, gateway(scope))
        return "笔记收件箱已消费至修订 ${checkpoint.consumedRevision} / ${checkpoint.serverRevision}；仅拉取一页，未发送或附着本机笔记"
    }

    fun savedConflicts(scope: ProgressCredentialScope): String {
        require(scope.gatewayOrigin.startsWith("http://127.0.0.1:")) { "SYNC_LOOPBACK_GATEWAY_REQUIRED" }
        val conflicts = requireNotNull(noteInbox) { "SYNC_NOTE_INBOX_UNAVAILABLE" }
            .recentConflicts(scope).mapNotNull { it.conflict?.let { copy -> it to copy } }
        if (conflicts.isEmpty()) return "该测试会话没有已保存的冲突副本"
        return conflicts.joinToString("\n\n") { (change, copy) ->
            "副本 ${change.entityId}（修订 ${change.revision}）\n" +
                "原笔记 ${copy.originalNoteId} · 基线 ${copy.baseRevision}\n" +
                "来源设备 ${copy.sourceDeviceId}\n" +
                "客户端创建 ${copy.clientCreatedAt} · 服务端创建 ${copy.createdAt}\n" +
                "锚点 ${copy.note.anchor.anchorProfile} / ${copy.note.anchor.documentVersionHash} / " +
                "${copy.note.anchor.anchorOrdinal}\n${copy.note.text}"
        }
    }

    fun discardNext(scope: ProgressCredentialScope): String {
        val item = outbox.pending(scope).firstOrNull { it.status == ProgressOutboxStatus.BLOCKED }
            ?: outbox.pending(scope).firstOrNull() ?: return "没有可丢弃的本机操作"
        if (!outbox.discard(scope, item.operationId)) throw UserFacingFailure("队列已变化，请重试")
        return "已丢弃一条本机待发操作；不会撤回已提交的远端进度"
    }

    fun unbind(scope: ProgressCredentialScope, document: LocalDocument): Boolean =
        library.unbindCurrentProgress(document, scope.bindingScope())

    fun sendNext(scope: ProgressCredentialScope): String {
        val item = outbox.pending(scope).firstOrNull { it.status == ProgressOutboxStatus.QUEUED }
            ?: return "没有可发送的测试操作"
        val document = library.documents().firstOrNull { it.id == item.documentId }
        val binding = document?.let { library.readingProgressBinding(it, scope.bindingScope()) }
        if (document == null || binding?.id != item.bindingId || binding.fingerprint != item.preview.documentVersionHash) {
            outbox.block(scope, item.operationId, "SYNC_BINDING_CHANGED")
            return "本地版本或绑定已变化；未发送"
        }
        requireSample(document)
        val remote = gateway(scope)
        val confirmed = try {
            remote.validateSession()
            val current = snapshot(remote, item.preview.entityId)
            if (current.checkpoint.epoch != item.syncEpoch ||
                (current.progress != null && !current.progress.deleted && current.progress.version != item.preview.documentVersionHash)) {
                outbox.block(scope, item.operationId, "REBASE_REQUIRED")
                return "远端纪元或版本已变化，无法确认旧操作；未发送"
            }
            if (current.progress?.deleted == true && current.progress.revision <= item.entityBaseRevision) {
                outbox.block(scope, item.operationId, "SYNC_REMOTE_PROGRESS_DELETED")
                return "远端进度已删除；未发送"
            }
            remote.push(item.operationId, item.request())
        } catch (failure: ProgressHttpRejected) {
            if (failure.conflict) {
                outbox.block(scope, item.operationId, failure.code)
                return "远端拒绝该操作；本机阅读和草稿保留"
            }
            throw failure
        }
        if (!outbox.ack(scope, item.operationId, confirmed)) throw UserFacingFailure("本机确认状态已变化，请检查队列")
        return "远端已确认测试进度（修订 $confirmed）"
    }

    fun clearCredential() = credentials.delete()

    private fun requireSample(document: LocalDocument) {
        val id = document.title.removePrefix(SAMPLE_PREFIX).removeSuffix(".txt")
        val parsed = runCatching { UUID.fromString(id) }.getOrNull()
        if (document.markdown || parsed?.toString() != id || document.title != "$SAMPLE_PREFIX$id.txt" ||
            validatedImportFingerprint(sample(id), false) != document.fingerprint) {
            throw UserFacingFailure("联调只允许使用本应用生成的合成示例")
        }
    }

    private fun sample(id: String) = "Synthetic reading sample $id\n\nSecond paragraph".encodeToByteArray()

    private fun gateway(scope: ProgressCredentialScope, token: () -> String? = { credentials.read(scope) }) =
        ProgressHttp(URI(scope.gatewayOrigin), token, UUID.fromString(scope.sessionId), UUID.fromString(scope.deviceId))

    private fun ProgressCredentialScope.bindingScope() =
        ProgressBindingScope(UUID.fromString(sessionId), UUID.fromString(deviceId), gatewayOrigin)

    override fun close() {
        noteInbox?.close()
        outbox.close()
        library.close()
    }

    private fun ProgressOutboxItem.request(): String = JSONObject().apply {
        put("deviceId", scope.deviceId)
        put("syncEpoch", syncEpoch)
        put("baseRevision", baseRevision)
        put("operations", JSONArray().put(JSONObject().apply {
            put("operationId", operationId)
            put("entityType", "READING_PROGRESS")
            put("entityId", preview.entityId)
            put("operationType", "UPSERT")
            put("baseRevision", entityBaseRevision)
            put("syncEpoch", syncEpoch)
            put("payloadSchemaVersion", 1)
            put("payload", JSONObject().apply {
                put("documentVersionHash", preview.documentVersionHash)
                put("progressPercent", preview.progressPercent)
            })
            put("clientCreatedAt", clientCreatedAt)
        }))
    }.toString()

    private data class Snapshot(val checkpoint: ProgressCheckpoint, val progress: RemoteProgress?)

    private fun snapshot(remote: ProgressHttp, entityId: String): Snapshot {
        var cursor: String? = null
        var revision = 0L
        var baseline: ProgressCheckpoint? = null
        var progress: RemoteProgress? = null
        repeat(5) {
            val page = remote.pull(cursor)
            val checkpoint = page.checkpoint
            val first = baseline ?: checkpoint.also { baseline = it }
            if (first.epoch != checkpoint.epoch || first.revision != checkpoint.revision || checkpoint.revision < revision ||
                (checkpoint.revision > revision && (page.revisions.firstOrNull() != revision + 1 || checkpoint.cursor == cursor))) {
                throw UserFacingFailure("远端历史不连续或正在变化，请重试")
            }
            progress = page.changes.lastOrNull { it.entityId == entityId } ?: progress
            revision = page.revisions.lastOrNull() ?: revision
            if (revision == checkpoint.revision) return Snapshot(checkpoint, progress)
            cursor = checkpoint.cursor
        }
        throw UserFacingFailure("测试历史超过 500 条；未使用不完整的远端状态")
    }

    private companion object {
        const val SAMPLE_PREFIX = "reader-sync-example-"
    }
}
