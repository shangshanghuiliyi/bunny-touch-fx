package com.bunnytouch.fx.hub

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.bunnytouch.fx.R
import com.bunnytouch.fx.databinding.ActivityTopicDetailBinding
import com.bunnytouch.fx.update.UpdateManager
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.io.File
import java.util.concurrent.Executors

/**
 * Topic 详情页：
 * - 📘 内置 Markdown 说明书区（支持直接上传 .md 文件 或 App 内新建编辑，一键紫韵排版阅读）
 * - 📎 50MB 文件收发与用途留档区（下载后如果是 .apk 直接点击“一键安装”拉起系统安装界面！）
 * - 💬 评论 / ✨ 提需求 / 📷 问题截图（1~4 张）互动区（点击截图全屏双指缩放，每人只能删除自己发的内容）
 */
class TopicDetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TOPIC_ID = "extra_topic_id"
        const val EXTRA_OPEN_GUIDE_ID = "extra_open_guide_id"
    }

    private lateinit var binding: ActivityTopicDetailBinding
    private val ioPool = Executors.newCachedThreadPool()

    private var topicId: String = ""
    private var openGuideIdOnFirstLoad: String? = null
    private var currentTopic: TopicItem? = null
    private var currentSession: HubSession? = null

    private var selectedCommentKind: String = TopicComment.KIND_COMMENT
    private val selectedScreenshotUris = mutableListOf<Uri>()

    // 1. 选择任意待上传文件（≤50MB）
    private val pickAnyFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                promptPurposeNoteAndUploadFile(uri)
            }
        }

    // 2. 选择本地 .md 说明书文件
    private val pickMdFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importMarkdownFromUri(uri)
            }
        }

    // 3. 选择 1~4 张问题截图
    private val pickScreenshotsLauncher =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            selectedScreenshotUris.clear()
            selectedScreenshotUris.addAll(uris.take(4))
            if (selectedCommentKind == TopicComment.KIND_COMMENT) {
                setComposerKind(TopicComment.KIND_ISSUE_SCREENSHOT)
            }
            refreshSelectedScreenshotsUi()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTopicDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        topicId = intent.getStringExtra(EXTRA_TOPIC_ID) ?: ""
        openGuideIdOnFirstLoad = intent.getStringExtra(EXTRA_OPEN_GUIDE_ID)
        currentSession = SupabaseHubClient.getSavedSession(this)

        if (topicId.isBlank() || currentSession == null) {
            Toast.makeText(this, "请先登录工单历史记录", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        setupActions()
        loadAllTopicData()
    }

    override fun onResume() {
        super.onResume()
        // 如果刚从“允许安装未知应用”开关返回，自动继续安装刚下载好的 APK
        val pending = UpdateManager.pendingInstallApkFile
        if (pending != null && pending.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                UpdateManager.installApk(this, pending)
            }
        }
    }

    private fun setupActions() {
        binding.btnDetailBack.setOnClickListener { finish() }
        binding.btnDetailRefresh.setOnClickListener { loadAllTopicData() }

        binding.btnDetailArchive.setOnClickListener {
            val t = currentTopic ?: return@setOnClickListener
            val targetStatus = if (t.isArchived) "active" else "archived"
            ioPool.execute {
                try {
                    SupabaseHubClient.updateTopicArchiveOrPin(this, t, newStatus = targetStatus)
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (targetStatus == "archived") "已归档留存 📦" else "已恢复为进行中 ✨",
                            Toast.LENGTH_SHORT
                        ).show()
                        loadAllTopicData()
                    }
                } catch (e: Throwable) {
                    runOnUiThread { Toast.makeText(this, "操作失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                }
            }
        }

        binding.btnDetailPin.setOnClickListener {
            val t = currentTopic ?: return@setOnClickListener
            val newPin = !t.isPinned
            ioPool.execute {
                try {
                    SupabaseHubClient.updateTopicArchiveOrPin(this, t, newPinned = newPin)
                    runOnUiThread {
                        Toast.makeText(this, if (newPin) "已置顶 📌" else "已取消置顶", Toast.LENGTH_SHORT).show()
                        loadAllTopicData()
                    }
                } catch (e: Throwable) {
                    runOnUiThread { Toast.makeText(this, "操作失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                }
            }
        }

        binding.btnDetailDeleteTopic.setOnClickListener {
            val t = currentTopic ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("删除整个工单？")
                .setMessage("删除《${t.title}》将同时移除其中的说明书、文件和历史记录（仅创建者本人可删）。")
                .setPositiveButton("确定删除") { _, _ ->
                    ioPool.execute {
                        try {
                            SupabaseHubClient.deleteTopic(this, t)
                            runOnUiThread {
                                Toast.makeText(this, "已删除工单", Toast.LENGTH_SHORT).show()
                                setResult(RESULT_OK)
                                finish()
                            }
                        } catch (e: Throwable) {
                            runOnUiThread { Toast.makeText(this, "删除失败: ${e.message}", Toast.LENGTH_LONG).show() }
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.btnAddGuide.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("📘 添加 Markdown 说明书")
                .setItems(arrayOf("📂 从手机/平板上传 .md 文件", "✍️ 直接在软件内粘贴/编写 Markdown")) { _, which ->
                    if (which == 0) {
                        pickMdFileLauncher.launch(arrayOf("*/*"))
                    } else {
                        showMarkdownEditorDialog(existing = null)
                    }
                }
                .show()
        }

        binding.btnUploadFile.setOnClickListener {
            pickAnyFileLauncher.launch(arrayOf("*/*"))
        }

        binding.btnKindComment.setOnClickListener { setComposerKind(TopicComment.KIND_COMMENT) }
        binding.btnKindRequest.setOnClickListener { setComposerKind(TopicComment.KIND_REQUEST) }
        binding.btnKindScreenshot.setOnClickListener { setComposerKind(TopicComment.KIND_ISSUE_SCREENSHOT) }

        binding.btnPickScreenshots.setOnClickListener {
            pickScreenshotsLauncher.launch("image/*")
        }

        binding.tvSelectedScreenshotsHint.setOnClickListener {
            selectedScreenshotUris.clear()
            refreshSelectedScreenshotsUi()
        }

        binding.btnSendComment.setOnClickListener {
            sendCommentOrScreenshots()
        }
    }

    private fun setComposerKind(kind: String) {
        selectedCommentKind = kind
        val purple = ContextCompat.getColor(this, R.color.purple_primary)
        val muted = ContextCompat.getColor(this, R.color.text_secondary)
        val white = Color.WHITE
        val btns = listOf(
            binding.btnKindComment to TopicComment.KIND_COMMENT,
            binding.btnKindRequest to TopicComment.KIND_REQUEST,
            binding.btnKindScreenshot to TopicComment.KIND_ISSUE_SCREENSHOT
        )
        for ((btn, k) in btns) {
            if (k == kind) {
                btn.backgroundTintList = ColorStateList.valueOf(purple)
                btn.setTextColor(white)
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.setTextColor(muted)
            }
        }
        binding.etCommentInput.hint = when (kind) {
            TopicComment.KIND_REQUEST -> "写下想要的新需求或建议..."
            TopicComment.KIND_ISSUE_SCREENSHOT -> "描述一下截图里遇到的问题..."
            else -> "写下评论、补充说明或留言..."
        }
    }

    private fun refreshSelectedScreenshotsUi() {
        val cnt = selectedScreenshotUris.size
        binding.btnPickScreenshots.text = "🖼️ 选图($cnt/4)"
        if (cnt > 0) {
            binding.tvSelectedScreenshotsHint.visibility = View.VISIBLE
            binding.tvSelectedScreenshotsHint.text = "已选 $cnt 张问题截图，输入描述后点发送即可上传（点此清空已选）"
        } else {
            binding.tvSelectedScreenshotsHint.visibility = View.GONE
        }
    }

    private fun loadAllTopicData() {
        ioPool.execute {
            try {
                // 进入本 Topic 自动消除本 Topic 对应的未读小铃铛提醒
                SupabaseHubClient.markTopicNotificationsRead(this, topicId)
                val topic = SupabaseHubClient.getTopic(this, topicId)
                if (topic == null) {
                    runOnUiThread {
                        Toast.makeText(this, "该 Topic 已被删除", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return@execute
                }
                val guides = SupabaseHubClient.listGuides(this, topicId)
                val files = SupabaseHubClient.listFiles(this, topicId)
                val comments = SupabaseHubClient.listComments(this, topicId)

                runOnUiThread {
                    currentTopic = topic
                    renderTopicHeader(topic)
                    renderGuides(guides)
                    renderFiles(files)
                    renderComments(comments)

                    // 如果是从小铃铛通知直接点某份 MD 说明书进来的，自动弹开阅读器
                    val targetGuideId = openGuideIdOnFirstLoad
                    if (targetGuideId != null) {
                        openGuideIdOnFirstLoad = null
                        guides.firstOrNull { it.id == targetGuideId }?.let { openGuideReader(it) }
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "加载失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun renderTopicHeader(t: TopicItem) {
        val meUid = currentSession?.userId ?: ""
        binding.tvDetailTitle.text = (if (t.isPinned) "📌 " else "") + t.title
        val statusText = if (t.isArchived) "📦 已留档" else "✨ 进行中"
        val creatorName = HubSession.displayNameOf(t.createdBy)
        binding.tvDetailMeta.text = "$statusText · $creatorName 创建于 ${SupabaseHubClient.formatFriendlyTime(t.createdAt)}"
        binding.tvDetailDesc.text = t.description.ifBlank { "暂无工单简介" }
        binding.btnDetailArchive.text = if (t.isArchived) "恢复进行" else "归档留存"
        binding.btnDetailPin.text = if (t.isPinned) "取消置顶" else "📌 置顶工单"
        // 严格权限：仅创建者本人显示删除 Topic 按钮
        binding.btnDetailDeleteTopic.visibility = if (t.authorUid == meUid) View.VISIBLE else View.GONE
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ==================== 渲染 ①：MD 说明书列表 ====================
    private fun renderGuides(guides: List<TopicGuide>) {
        val box = binding.containerGuides
        box.removeAllViews()
        if (guides.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "暂无说明书，点右上角【+ 新建/传 MD】即可上传 .md 教程或直接编写"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
                setPadding(dp(2), dp(6), dp(2), dp(4))
            })
            return
        }
        for (g in guides) {
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_soft_fill))
                strokeColor = ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_card_stroke)
                strokeWidth = dp(1)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(10), dp(10))
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = "📄 ${g.title}"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_primary))
            })
            col.addView(TextView(this).apply {
                text = "${HubSession.displayNameOf(g.author)} · 更新于 ${SupabaseHubClient.formatFriendlyTime(g.updatedAt)}"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
            })
            row.addView(col)

            row.addView(MaterialButton(this).apply {
                text = "在线阅读"
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.WHITE)
                cornerRadius = dp(16)
                insetTop = 0
                insetBottom = 0
                backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_primary))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                setOnClickListener { openGuideReader(g) }
            })
            card.addView(row)
            card.setOnClickListener { openGuideReader(g) }
            box.addView(card)
        }
    }

    private fun openGuideReader(g: TopicGuide) {
        val isMine = g.authorUid == currentSession?.userId
        HubDialogs.showMarkdownReaderDialog(
            activity = this,
            title = g.title,
            markdownContent = g.markdownContent,
            subtitle = "${HubSession.displayNameOf(g.author)} · ${SupabaseHubClient.formatFriendlyTime(g.updatedAt)}",
            canEditOrDelete = isMine,
            onEdit = { showMarkdownEditorDialog(existing = g) },
            onDelete = {
                ioPool.execute {
                    try {
                        SupabaseHubClient.deleteGuide(this, g)
                        runOnUiThread {
                            Toast.makeText(this, "已删除说明书", Toast.LENGTH_SHORT).show()
                            loadAllTopicData()
                        }
                    } catch (e: Throwable) {
                        runOnUiThread { Toast.makeText(this, "删除失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                    }
                }
            }
        )
    }

    private fun showMarkdownEditorDialog(existing: TopicGuide?) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(8))
        }
        val etTitle = EditText(this).apply {
            hint = "说明书标题（如：华为平板3步使用指南.md）"
            setText(existing?.title ?: "")
        }
        val etContent = EditText(this).apply {
            hint = "粘贴或编写 Markdown 内容（支持 # 标题、**加粗**、1. 步骤列表、```代码块```）"
            minLines = 7
            maxLines = 14
            gravity = Gravity.TOP or Gravity.START
            setText(existing?.markdownContent ?: "")
        }
        container.addView(etTitle)
        container.addView(etContent)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "✍️ 新建 Markdown 说明书" else "✍️ 编辑说明书")
            .setView(container)
            .setPositiveButton("保存并通知对方") { _, _ ->
                val t = etTitle.text.toString().trim()
                val md = etContent.text.toString()
                if (t.isEmpty() || md.isBlank()) {
                    Toast.makeText(this, "标题和正文都不能为空哦~", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val topicTitle = currentTopic?.title ?: "主题"
                ioPool.execute {
                    try {
                        if (existing == null) {
                            SupabaseHubClient.createGuide(this, topicId, topicTitle, t, md)
                        } else {
                            SupabaseHubClient.updateGuide(this, existing, topicTitle, t, md)
                        }
                        runOnUiThread {
                            Toast.makeText(this, "说明书已保存 📘", Toast.LENGTH_SHORT).show()
                            loadAllTopicData()
                        }
                    } catch (e: Throwable) {
                        runOnUiThread { Toast.makeText(this, "保存失败: ${e.message}", Toast.LENGTH_LONG).show() }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun importMarkdownFromUri(uri: Uri) {
        val (name, size) = queryFileMeta(uri)
        if (size > 2L * 1024L * 1024L) {
            Toast.makeText(this, "Markdown 文本文件过大（建议 2MB 以内）", Toast.LENGTH_SHORT).show()
            return
        }
        ioPool.execute {
            try {
                val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: throw IllegalStateException("读取 .md 文件失败")
                val topicTitle = currentTopic?.title ?: "主题"
                SupabaseHubClient.createGuide(this, topicId, topicTitle, name, text)
                runOnUiThread {
                    Toast.makeText(this, "已导入说明书《$name》📘", Toast.LENGTH_SHORT).show()
                    loadAllTopicData()
                }
            } catch (e: Throwable) {
                runOnUiThread { Toast.makeText(this, "导入失败: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    // ==================== 渲染 ②：文件收发与 APK 一键直装 ====================
    private fun renderFiles(files: List<TopicFile>) {
        val box = binding.containerFiles
        box.removeAllViews()
        if (files.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "暂无留档文件，点右上角【+ 上传文件】支持 PDF / ZIP / APK / 文档 / 图片（≤200MB）"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
                setPadding(dp(2), dp(6), dp(2), dp(4))
            })
            return
        }
        val meUid = currentSession?.userId ?: ""
        for (f in files) {
            val existingLocal = SupabaseHubClient.getDownloadedLocalFileIfExists(this, f)
            val card = MaterialCardView(this).apply {
                radius = dp(14).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(Color.parseColor("#FAF7FF"))
                strokeColor = ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_card_stroke)
                strokeWidth = dp(1)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            val rootCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconEmoji = when {
                f.isApk -> "📦"
                f.isMarkdown -> "📘"
                f.isImage -> "🖼️"
                f.fileName.lowercase().endsWith(".pdf") -> "📕"
                f.fileName.lowercase().endsWith(".zip") || f.fileName.lowercase().endsWith(".rar") -> "🗜️"
                else -> "📄"
            }
            val infoCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            infoCol.addView(TextView(this).apply {
                text = "$iconEmoji ${f.fileName}"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_primary))
            })
            if (f.purposeNote.isNotBlank()) {
                infoCol.addView(TextView(this).apply {
                    text = "用途：${f.purposeNote}"
                    textSize = 12.5f
                    setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_primary_dark))
                    setPadding(0, dp(2), 0, 0)
                })
            }
            infoCol.addView(TextView(this).apply {
                text = "${SupabaseHubClient.formatFileSize(f.fileSize)} · ${HubSession.displayNameOf(f.uploadedBy)} 上传于 ${SupabaseHubClient.formatFriendlyTime(f.createdAt)}"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
                setPadding(0, dp(2), 0, 0)
            })
            topRow.addView(infoCol)
            rootCol.addView(topRow)

            // 按钮行：下载 / 一键安装 APK / 打开 / 删除（仅本人上传可见）
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, 0)
            }

            if (f.authorUid == meUid) {
                btnRow.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "删除"
                    isAllCaps = false
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#DC2626"))
                    cornerRadius = dp(15)
                    insetTop = 0
                    insetBottom = 0
                    minWidth = 0
                    setPadding(dp(10), 0, dp(10), 0)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                        marginEnd = dp(8)
                    }
                    setOnClickListener {
                        AlertDialog.Builder(this@TopicDetailActivity)
                            .setTitle("删除该文件？")
                            .setMessage("确定从云端删除《${f.fileName}》吗？")
                            .setPositiveButton("确定删除") { _, _ ->
                                ioPool.execute {
                                    try {
                                        SupabaseHubClient.deleteFile(this@TopicDetailActivity, f)
                                        runOnUiThread {
                                            Toast.makeText(this@TopicDetailActivity, "已删除文件", Toast.LENGTH_SHORT).show()
                                            loadAllTopicData()
                                        }
                                    } catch (e: Throwable) {
                                        runOnUiThread { Toast.makeText(this@TopicDetailActivity, "删除失败: ${e.message}", Toast.LENGTH_SHORT).show() }
                                    }
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                })
            }

            if (existingLocal != null) {
                // 已下载到本地：APK 直接显示【一键安装 APK】，其他显示【打开】+【重下】
                btnRow.addView(MaterialButton(this).apply {
                    text = when {
                        f.isApk -> "📦 一键安装 APK"
                        f.isMarkdown -> "📘 在线阅读"
                        f.isImage -> "🔍 查看大图"
                        else -> "📂 打开文件"
                    }
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    cornerRadius = dp(16)
                    insetTop = 0
                    insetBottom = 0
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_primary))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                    setOnClickListener { openDownloadedFile(f, existingLocal) }
                })
            } else {
                btnRow.addView(MaterialButton(this).apply {
                    text = if (f.isApk) "下载安装包" else "下载"
                    isAllCaps = false
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    cornerRadius = dp(16)
                    insetTop = 0
                    insetBottom = 0
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_primary))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                    setOnClickListener { startDownloadTopicFile(f) }
                })
            }

            rootCol.addView(btnRow)
            card.addView(rootCol)
            box.addView(card)
        }
    }

    private fun promptPurposeNoteAndUploadFile(uri: Uri) {
        val (fileName, fileSize) = queryFileMeta(uri)
        val mime = contentResolver.getType(uri) ?: "application/octet-stream"
        if (fileSize > SupabaseHubClient.MAX_UPLOAD_BYTES) {
            Toast.makeText(this, "文件超过 50MB 上限啦（当前 ${SupabaseHubClient.formatFileSize(fileSize)}）", Toast.LENGTH_LONG).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        container.addView(TextView(this).apply {
            text = "已选文件：$fileName（${SupabaseHubClient.formatFileSize(fileSize)}）"
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_primary))
        })
        val etNote = EditText(this).apply {
            hint = "填写文件用途备注（选填，方便以后一眼分清是干嘛的~）"
        }
        container.addView(etNote)

        AlertDialog.Builder(this)
            .setTitle("📎 上传文件至当前工单")
            .setView(container)
            .setPositiveButton("开始上传") { _, _ ->
                executeFileUpload(uri, fileName, fileSize, mime, etNote.text.toString().trim())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun executeFileUpload(uri: Uri, fileName: String, fileSize: Long, mime: String, note: String) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(14))
        }
        val tvProg = TextView(this).apply { text = "正在加密上传至私有空间 (0%)..." }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        container.addView(tvProg)
        container.addView(pb)

        val dlg = AlertDialog.Builder(this)
            .setTitle("上传中：$fileName")
            .setView(container)
            .setCancelable(false)
            .create()
        dlg.show()

        val topicTitle = currentTopic?.title ?: "主题"
        ioPool.execute {
            try {
                SupabaseHubClient.uploadFile(
                    context = this,
                    topicId = topicId,
                    topicTitle = topicTitle,
                    uri = uri,
                    fileName = fileName,
                    fileSize = fileSize,
                    mimeType = mime,
                    purposeNote = note
                ) { pct ->
                    runOnUiThread {
                        pb.progress = pct
                        tvProg.text = "正在加密上传至私有空间 ($pct%)..."
                    }
                }
                runOnUiThread {
                    runCatching { dlg.dismiss() }
                    Toast.makeText(this, "上传成功并已提醒对方 🔔", Toast.LENGTH_SHORT).show()
                    loadAllTopicData()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    runCatching { dlg.dismiss() }
                    Toast.makeText(this, "上传失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startDownloadTopicFile(tf: TopicFile) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(14))
        }
        val tvProg = TextView(this).apply { text = "正在下载 (0%)..." }
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        container.addView(tvProg)
        container.addView(pb)

        val dlg = AlertDialog.Builder(this)
            .setTitle("下载中：${tf.fileName}")
            .setView(container)
            .setCancelable(false)
            .create()
        dlg.show()

        ioPool.execute {
            try {
                val localFile = SupabaseHubClient.downloadFileToLocal(this, tf) { pct ->
                    runOnUiThread {
                        pb.progress = pct
                        tvProg.text = "正在高速下载 ($pct%)..."
                    }
                }
                runOnUiThread {
                    runCatching { dlg.dismiss() }
                    loadAllTopicData()
                    if (tf.isApk) {
                        AlertDialog.Builder(this)
                            .setTitle("📦 安装包下载完成")
                            .setMessage("《${tf.fileName}》已下载完毕，是否立刻跳转到系统安装界面？")
                            .setPositiveButton("立即安装") { _, _ ->
                                UpdateManager.installApk(this, localFile)
                            }
                            .setNegativeButton("稍后再装", null)
                            .show()
                    } else {
                        Toast.makeText(this, "下载完成 ✨", Toast.LENGTH_SHORT).show()
                        openDownloadedFile(tf, localFile)
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    runCatching { dlg.dismiss() }
                    Toast.makeText(this, "下载失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openDownloadedFile(tf: TopicFile, localFile: File) {
        when {
            tf.isApk -> {
                UpdateManager.installApk(this, localFile)
            }
            tf.isMarkdown -> {
                val content = runCatching { localFile.readText(Charsets.UTF_8) }.getOrDefault("")
                HubDialogs.showMarkdownReaderDialog(
                    activity = this,
                    title = tf.fileName,
                    markdownContent = content,
                    subtitle = "${HubSession.displayNameOf(tf.uploadedBy)} 上传的 .md 文件"
                )
            }
            tf.isImage -> {
                val bmp = android.graphics.BitmapFactory.decodeFile(localFile.absolutePath)
                if (bmp != null) {
                    HubDialogs.showZoomableImageDialog(this, bmp, tf.purposeNote.ifBlank { tf.fileName })
                }
            }
            else -> {
                try {
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", localFile)
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, tf.mimeType.ifBlank { "*/*" })
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(Intent.createChooser(intent, "选择应用打开 ${tf.fileName}"))
                } catch (_: Throwable) {
                    Toast.makeText(this, "未找到可打开该格式的应用，文件已保存在本地缓存", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ==================== 渲染 ③：评论、需求与 1~4 张问题截图 ====================
    private fun renderComments(comments: List<TopicComment>) {
        val box = binding.containerComments
        box.removeAllViews()
        if (comments.isEmpty()) {
            box.addView(TextView(this).apply {
                text = "还没有评论、需求或问题截图，在最下方输入内容或选截图发送吧 💬"
                textSize = 12.5f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
                setPadding(dp(2), dp(8), dp(2), dp(4))
            })
            return
        }
        val meUid = currentSession?.userId ?: ""
        for (c in comments) {
            val card = MaterialCardView(this).apply {
                radius = dp(15).toFloat()
                cardElevation = 0f
                val bg = when (c.kind) {
                    TopicComment.KIND_REQUEST -> Color.parseColor("#FDF4FF")
                    TopicComment.KIND_ISSUE_SCREENSHOT -> Color.parseColor("#FFF7ED")
                    else -> Color.parseColor("#FAF7FF")
                }
                setCardBackgroundColor(bg)
                strokeColor = ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_card_stroke)
                strokeWidth = dp(1)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }

            // 头像 + 名字 + 身份/状态徽章 + 删除（仅本人）
            val headRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            headRow.addView(ImageView(this).apply {
                setImageResource(HubDialogs.avatarResOf(c.author))
                layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            })
            val nameCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                }
            }
            val kindBadge = when (c.kind) {
                TopicComment.KIND_REQUEST -> " · ✨ 提需求"
                TopicComment.KIND_ISSUE_SCREENSHOT -> " · 📷 问题截图"
                else -> ""
            }
            nameCol.addView(TextView(this).apply {
                text = "${HubSession.displayNameOf(c.author)}$kindBadge"
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_primary))
            })
            nameCol.addView(TextView(this).apply {
                text = SupabaseHubClient.formatFriendlyTime(c.createdAt)
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_secondary))
            })
            headRow.addView(nameCol)

            if (c.kind == TopicComment.KIND_REQUEST || c.kind == TopicComment.KIND_ISSUE_SCREENSHOT) {
                headRow.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = if (c.isResolved) "✅ 已搞定" else "⏳ 待处理"
                    isAllCaps = false
                    textSize = 11f
                    setTextColor(
                        if (c.isResolved) ContextCompat.getColor(this@TopicDetailActivity, R.color.status_ok_text)
                        else ContextCompat.getColor(this@TopicDetailActivity, R.color.status_warn_text)
                    )
                    cornerRadius = dp(14)
                    insetTop = 0
                    insetBottom = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28))
                    setOnClickListener {
                        val topicTitle = currentTopic?.title ?: "主题"
                        ioPool.execute {
                            runCatching {
                                SupabaseHubClient.toggleCommentResolved(this@TopicDetailActivity, c, topicTitle, !c.isResolved)
                            }
                            runOnUiThread { loadAllTopicData() }
                        }
                    }
                })
            }

            if (c.authorUid == meUid) {
                headRow.addView(TextView(this).apply {
                    text = "删除"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#DC2626"))
                    setPadding(dp(8), dp(4), dp(2), dp(4))
                    setOnClickListener {
                        AlertDialog.Builder(this@TopicDetailActivity)
                            .setTitle("删除这条记录？")
                            .setMessage("仅可删除自己发送的评论或问题截图，确定删除吗？")
                            .setPositiveButton("确定删除") { _, _ ->
                                ioPool.execute {
                                    runCatching { SupabaseHubClient.deleteComment(this@TopicDetailActivity, c) }
                                    runOnUiThread { loadAllTopicData() }
                                }
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                })
            }
            col.addView(headRow)

            if (c.content.isNotBlank()) {
                col.addView(TextView(this).apply {
                    text = c.content
                    textSize = 14f
                    setTextColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.text_primary))
                    setLineSpacing(dp(2).toFloat(), 1.1f)
                    setPadding(0, dp(8), 0, 0)
                })
            }

            // 问题截图缩略图横向画廊（点击全屏双指放大查看！）
            if (c.imagePaths.isNotEmpty()) {
                val hsv = HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                val imgStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for (path in c.imagePaths) {
                    val thumb = ImageView(this).apply {
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        setBackgroundColor(ContextCompat.getColor(this@TopicDetailActivity, R.color.purple_soft_fill))
                        layoutParams = LinearLayout.LayoutParams(dp(108), dp(108)).apply {
                            marginEnd = dp(8)
                        }
                    }
                    ioPool.execute {
                        val bmp = SupabaseHubClient.loadPrivateImageBitmap(this@TopicDetailActivity, path)
                        if (bmp != null) {
                            runOnUiThread {
                                thumb.setImageBitmap(bmp)
                                thumb.setOnClickListener {
                                    HubDialogs.showZoomableImageDialog(this@TopicDetailActivity, bmp, c.content)
                                }
                            }
                        }
                    }
                    imgStrip.addView(thumb)
                }
                hsv.addView(imgStrip)
                col.addView(hsv)
            }

            card.addView(col)
            box.addView(card)
        }
    }

    private fun sendCommentOrScreenshots() {
        val text = binding.etCommentInput.text.toString().trim()
        val imgs = selectedScreenshotUris.toList()
        if (text.isEmpty() && imgs.isEmpty()) {
            Toast.makeText(this, "请先输入文字内容或选择问题截图哦~", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnSendComment.isEnabled = false
        binding.btnSendComment.text = "发送中..."
        val topicTitle = currentTopic?.title ?: "主题"
        val kind = selectedCommentKind

        ioPool.execute {
            try {
                SupabaseHubClient.postCommentWithScreenshots(
                    context = this,
                    topicId = topicId,
                    topicTitle = topicTitle,
                    kind = kind,
                    content = text,
                    screenshotUris = imgs
                )
                runOnUiThread {
                    binding.btnSendComment.isEnabled = true
                    binding.btnSendComment.text = "发送"
                    binding.etCommentInput.setText("")
                    selectedScreenshotUris.clear()
                    refreshSelectedScreenshotsUi()
                    Toast.makeText(this, "发送成功并已通知对方 🔔", Toast.LENGTH_SHORT).show()
                    loadAllTopicData()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    binding.btnSendComment.isEnabled = true
                    binding.btnSendComment.text = "发送"
                    Toast.makeText(this, "发送失败: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long> {
        var name = "未命名文件"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst()) {
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        return name to size
    }
}
