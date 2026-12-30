package reader.androidapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

internal class ProgressLabPanel(
    private val activity: Activity,
    private val coordinator: ProgressLabCoordinator,
    private val selection: () -> Pair<LocalDocument, Int>?,
    private val onSampleCreated: () -> Unit,
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val buttons = mutableListOf<Button>()
    private val status = TextView(activity)
    private var closed = false
    private var scope: ProgressCredentialScope? = null

    fun view(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(activity).apply { text = "阅读进度联调 · 仅回环网关与合成文档" })
        addView(status)
        addView(button("创建联调用合成文档") {
            run(onSuccess = onSampleCreated) { coordinator.createSample(); "合成文档已加入书架，请打开并选择段落" }
        })
        addView(button("验证或恢复测试会话") { credentials() })
        addView(button("绑定当前文档版本") {
            selected { document, _ ->
                confirm("确认只绑定当前 TXT / Markdown 的精确版本；不会发送正文。") {
                    run { coordinator.bind(activeScope(), document); "已绑定本机版本；没有上传" }
                }
            }
        })
        addView(button("查看远端进度（只读）") {
            selected { document, _ ->
                run { coordinator.previewRemote(activeScope(), document) }
            }
        })
        addView(TextView(activity).apply { text = "笔记收件箱 · 仅测试会话，本机独立保存，不附着段落" })
        addView(button("拉取一页笔记变更（只读）") {
            confirm("仅从已验证的回环会话拉取一页变更，保存笔记、墓碑与冲突副本；不发送笔记或修改本机段落。") {
                run { coordinator.pullNotePage(activeScope()) }
            }
        })
        addView(button("查看本机最近 100 条冲突副本") {
            run(display = { message ->
                val text = TextView(activity).apply { this.text = message; setPadding(24, 16, 24, 16) }
                val scroll = ScrollView(activity).apply { addView(text) }
                AlertDialog.Builder(activity).setTitle("最近 100 条冲突副本 · 仅本机查看")
                    .setView(scroll).setPositiveButton("关闭", null).show()
            }) { coordinator.savedConflicts(activeScope()) }
        })
        addView(button("准备当前段落进度") {
            selected { document, ordinal ->
                confirm("确认把当前段落的进度加入测试队列；本步骤只读取远端状态，不上传。") {
                    run { coordinator.queue(activeScope(), document, ordinal); "测试操作已持久排队，未发送" }
                }
            }
        })
        addView(button("查看待发状态") { run { coordinator.status(activeScope()) } })
        addView(button("解除当前版本的绑定") {
            selected { document, _ ->
                confirm("解除绑定后旧操作不能再发送；本机文档和草稿保留。") {
                    run { if (coordinator.unbind(activeScope(), document)) "已解除本机绑定" else "没有匹配的本机绑定" }
                }
            }
        })
        addView(button("丢弃一条待发或受阻操作") {
            confirm("优先丢弃最早受阻操作，否则丢弃最早待发操作；不会撤回已提交内容。") {
                run { coordinator.discardNext(activeScope()) }
            }
        })
        addView(button("发送下一条测试进度") {
            confirm("仅向已验证的回环网关发送一条待发操作：版本标识和阅读百分比，不发送正文或笔记。") {
                run { coordinator.sendNext(activeScope()) }
            }
        })
        addView(button("清除测试凭据") {
            confirm("清除凭据后停止发送；本地阅读和待发队列保留。") {
                run { coordinator.clearCredential(); scope = null; "测试凭据已清除" }
            }
        })
    }

    private fun credentials() {
        val fields = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val origin = field("http://127.0.0.1:端口", 32).apply { setText("http://127.0.0.1:") }
        val session = field("测试会话 UUID", 36)
        val device = field("测试设备 UUID", 36)
        val token = field("测试访问令牌（留空则恢复同一凭据）", 64).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            isSaveEnabled = false
        }
        listOf(origin, session, device, token).forEach { fields.addView(it) }
        AlertDialog.Builder(activity).setTitle("仅使用本地合成联调会话").setView(fields)
            .setNegativeButton("取消", null).setPositiveButton("验证") { _, _ ->
                val address = origin.text.toString().trim()
                val sessionId = session.text.toString().trim()
                val deviceId = device.text.toString().trim()
                val supplied = token.text.toString()
                token.text.clear()
                run {
                    val next = ProgressCredentialScope.loopbackLab(address, sessionId, deviceId)
                    coordinator.authenticate(next, supplied.ifEmpty { null })
                    scope = next
                    "测试会话已验证；不会自动收发"
                }
            }.show()
    }

    private fun field(hintText: String, length: Int) = EditText(activity).apply {
        hint = hintText
        setSingleLine()
        filters = arrayOf(InputFilter.LengthFilter(length))
        isSaveEnabled = false
    }

    private fun selected(use: (LocalDocument, Int) -> Unit) {
        val current = selection()
        if (current == null) status.text = "请先打开文档并选择一个段落" else use(current.first, current.second)
    }

    private fun activeScope() = scope ?: throw UserFacingFailure("请先验证测试会话")

    private fun button(title: String, click: () -> Unit) = Button(activity).apply {
        text = title
        setOnClickListener { click() }
        buttons.add(this)
    }

    private fun confirm(message: String, proceed: () -> Unit) {
        AlertDialog.Builder(activity).setMessage(message).setNegativeButton("取消", null)
            .setPositiveButton("确认") { _, _ -> proceed() }.show()
    }

    private fun run(onSuccess: () -> Unit = {}, display: ((String) -> Unit)? = null, action: () -> String) {
        if (closed) return
        buttons.forEach { it.isEnabled = false }
        status.text = "操作中…"
        worker.execute {
            var succeeded = true
            val message = try { action() } catch (failure: UserFacingFailure) {
                succeeded = false
                failure.message ?: "测试操作未完成"
            } catch (_: Exception) {
                succeeded = false
                "测试操作未确认；请核对凭据及待发状态"
            }
            main.post {
                if (!closed) {
                    status.text = if (succeeded && display != null) "已在本机查看冲突副本" else message
                    buttons.forEach { it.isEnabled = true }
                    if (succeeded) {
                        display?.invoke(message)
                        onSuccess()
                    }
                }
            }
        }
    }

    override fun close() {
        closed = true
        worker.execute { coordinator.close() }
        worker.shutdown()
    }
}
