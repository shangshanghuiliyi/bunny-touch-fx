package com.bunnytouch.fx.hub

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.bunnytouch.fx.R
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tasklist.TaskListPlugin
import io.noties.markwon.image.ImagesPlugin
import java.util.concurrent.Executors

/**
 * 专属文件盒的 4 个紫韵手账风通用弹窗：
 * 1. 首次身份选择 + 双人暗号登录弹窗（冰南南南南：紫兔帽露思头像 / zzy：酷萌耳机小猫头像）
 * 2. 🔔 小铃铛未读动态小信箱（带红点摘要、点击直达 Topic/MD、全部已读）
 * 3. 📘 内置紫韵 Markdown 说明书阅读器（Markwon 原生排版 + 代码块一键复制）
 * 4. 🔍 问题截图全屏双指缩放查看器
 */
object HubDialogs {

    private val ioPool = Executors.newCachedThreadPool()

    fun avatarResOf(memberKey: String): Int =
        if (memberKey == HubSession.MEMBER_BINGNAN) R.drawable.ic_launcher_rosy else R.drawable.avatar_zzy_cat

    /**
     * 1. 首次身份选择 + 暗号登录弹窗
     */
    fun showHubLoginDialog(
        activity: Activity,
        allowCancel: Boolean = true,
        onSuccess: (HubSession) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        var selectedMember = HubSession.MEMBER_BINGNAN

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(allowCancel)
        dialog.setCanceledOnTouchOutside(allowCancel)

        val card = MaterialCardView(activity).apply {
            radius = dp(24).toFloat()
            setCardBackgroundColor(Color.WHITE)
            strokeColor = ContextCompat.getColor(activity, R.color.purple_macaron)
            strokeWidth = dp(2)
            cardElevation = dp(6).toFloat()
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(22), dp(20), dp(18))
        }
        card.addView(root)

        root.addView(TextView(activity).apply {
            text = "🐰 欢迎进入工单历史记录"
            textSize = 18f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
        })

        root.addView(TextView(activity).apply {
            text = "首次进入请选一下你的身份并输入双人暗号，以后自动记住免密秒进~"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            setPadding(0, dp(6), 0, dp(14))
        })

        // 身份双卡片：冰南南南南 & zzy
        val roleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun buildRoleCard(key: String, name: String, avatarRes: Int): MaterialCardView {
            val c = MaterialCardView(activity).apply {
                radius = dp(18).toFloat()
                cardElevation = 0f
                strokeWidth = dp(2)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = if (key == HubSession.MEMBER_ZZY) dp(10) else 0
                }
            }
            val inner = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(10), dp(14), dp(10), dp(14))
            }
            inner.addView(ImageView(activity).apply {
                setImageResource(avatarRes)
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
            })
            inner.addView(TextView(activity).apply {
                text = name
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                setPadding(0, dp(8), 0, 0)
            })
            c.addView(inner)
            return c
        }

        val cardBn = buildRoleCard(HubSession.MEMBER_BINGNAN, "冰南南南南", R.drawable.ic_launcher_rosy)
        val cardZzy = buildRoleCard(HubSession.MEMBER_ZZY, "zzy", R.drawable.avatar_zzy_cat)
        roleRow.addView(cardBn)
        roleRow.addView(cardZzy)
        root.addView(roleRow)

        fun refreshCardStyles() {
            val purple = ContextCompat.getColor(activity, R.color.purple_primary)
            val softFill = ContextCompat.getColor(activity, R.color.purple_soft_fill)
            val strokeMuted = ContextCompat.getColor(activity, R.color.purple_card_stroke)

            val bnSelected = selectedMember == HubSession.MEMBER_BINGNAN
            cardBn.strokeColor = if (bnSelected) purple else strokeMuted
            cardBn.setCardBackgroundColor(if (bnSelected) softFill else Color.WHITE)
            cardZzy.strokeColor = if (!bnSelected) purple else strokeMuted
            cardZzy.setCardBackgroundColor(if (!bnSelected) softFill else Color.WHITE)
        }
        refreshCardStyles()

        cardBn.setOnClickListener {
            selectedMember = HubSession.MEMBER_BINGNAN
            refreshCardStyles()
        }
        cardZzy.setOnClickListener {
            selectedMember = HubSession.MEMBER_ZZY
            refreshCardStyles()
        }

        // 暗号输入框
        val etPasscode = EditText(activity).apply {
            hint = "输入 6 位双人专属暗号"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            textSize = 15f
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(ContextCompat.getColor(activity, R.color.purple_preview_bg))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(14)
            }
        }
        root.addView(etPasscode)

        val btnEnter = MaterialButton(activity).apply {
            text = "进入工单历史记录"
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            cornerRadius = dp(23)
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.purple_primary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply { topMargin = dp(14) }
        }
        root.addView(btnEnter)

        btnEnter.setOnClickListener {
            val code = etPasscode.text?.toString()?.trim() ?: ""
            if (code.length < 6) {
                Toast.makeText(activity, "请输入 6 位双人暗号哦~", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnEnter.isEnabled = false
            btnEnter.text = "正在安全验证..."
            ioPool.execute {
                try {
                    val session = SupabaseHubClient.signInWithPasscode(activity, selectedMember, code)
                    activity.runOnUiThread {
                        dialog.dismiss()
                        Toast.makeText(activity, "欢迎回来，${session.displayName} 💜", Toast.LENGTH_SHORT).show()
                        onSuccess(session)
                    }
                } catch (t: Throwable) {
                    activity.runOnUiThread {
                        btnEnter.isEnabled = true
                        btnEnter.text = "进入工单历史记录"
                        Toast.makeText(activity, t.message ?: "验证失败，请检查网络与暗号", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        dialog.setContentView(card)
        val screenW = activity.resources.displayMetrics.widthPixels
        val targetW = (screenW * 0.88f).toInt().coerceAtMost(dp(440))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    /**
     * 2. 🔔 小铃铛未读动态小信箱弹窗
     */
    fun showNotificationsInboxDialog(
        activity: Activity,
        onOpenTopicOrGuide: (topicId: String, guideId: String?) -> Unit,
        onUnreadCountUpdated: (Int) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = MaterialCardView(activity).apply {
            radius = dp(22).toFloat()
            setCardBackgroundColor(Color.WHITE)
            strokeColor = ContextCompat.getColor(activity, R.color.purple_macaron)
            strokeWidth = dp(2)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(14))
        }
        card.addView(root)

        // 顶部栏：标题 + 全部已读
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "🔔 专属新动态提醒"
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val btnMarkAll = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "全部已读"
            isAllCaps = false
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.purple_primary_dark))
            cornerRadius = dp(16)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        }
        header.addView(btnMarkAll)
        root.addView(header)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(340)
            ).apply { topMargin = dp(10) }
        }
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listBox)
        root.addView(scroll)

        val tvLoading = TextView(activity).apply {
            text = "正在拉取最新动态..."
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
            setPadding(0, dp(30), 0, dp(30))
        }
        listBox.addView(tvLoading)

        fun reloadList() {
            ioPool.execute {
                try {
                    val items = SupabaseHubClient.listNotifications(activity, unreadOnly = false)
                    val unreadCnt = items.count { !it.isRead }
                    activity.runOnUiThread {
                        onUnreadCountUpdated(unreadCnt)
                        listBox.removeAllViews()
                        if (items.isEmpty()) {
                            listBox.addView(TextView(activity).apply {
                                text = "暂时还没有新动态哦，去新建一个工单试试吧 💜"
                                gravity = Gravity.CENTER
                                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                                setPadding(dp(12), dp(40), dp(12), dp(40))
                            })
                            return@runOnUiThread
                        }

                        for (n in items) {
                            val rowCard = MaterialCardView(activity).apply {
                                radius = dp(14).toFloat()
                                cardElevation = 0f
                                setCardBackgroundColor(
                                    if (!n.isRead) ContextCompat.getColor(activity, R.color.purple_soft_fill)
                                    else Color.parseColor("#FAFAFC")
                                )
                                strokeColor = ContextCompat.getColor(
                                    activity,
                                    if (!n.isRead) R.color.purple_macaron else R.color.purple_card_stroke
                                )
                                strokeWidth = dp(1)
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT
                                ).apply { bottomMargin = dp(8) }
                            }
                            val row = LinearLayout(activity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(10), dp(10), dp(10), dp(10))
                            }
                            row.addView(ImageView(activity).apply {
                                setImageResource(avatarResOf(n.actor))
                                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                            })
                            val textCol = LinearLayout(activity).apply {
                                orientation = LinearLayout.VERTICAL
                                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    marginStart = dp(10)
                                }
                            }
                            textCol.addView(TextView(activity).apply {
                                text = (if (!n.isRead) "🔴 " else "") + n.summary
                                textSize = 13.5f
                                setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                            })
                            textCol.addView(TextView(activity).apply {
                                text = SupabaseHubClient.formatFriendlyTime(n.createdAt) +
                                    if (!n.isRead) " · 未读（点击直达）" else " · 已读"
                                textSize = 11.5f
                                setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
                                setPadding(0, dp(3), 0, 0)
                            })
                            row.addView(textCol)
                            rowCard.addView(row)

                            rowCard.setOnClickListener {
                                if (!n.isRead) {
                                    ioPool.execute {
                                        runCatching { SupabaseHubClient.markNotificationRead(activity, n.id) }
                                        val left = SupabaseHubClient.getUnreadCount(activity)
                                        activity.runOnUiThread { onUnreadCountUpdated(left) }
                                    }
                                }
                                dialog.dismiss()
                                if (n.topicId != null) {
                                    onOpenTopicOrGuide(n.topicId, n.guideId)
                                }
                            }
                            listBox.addView(rowCard)
                        }
                    }
                } catch (t: Throwable) {
                    activity.runOnUiThread {
                        listBox.removeAllViews()
                        listBox.addView(TextView(activity).apply {
                            text = "拉取通知失败：${t.message}"
                            setTextColor(ContextCompat.getColor(activity, R.color.status_warn_text))
                            setPadding(dp(8), dp(20), dp(8), dp(20))
                        })
                    }
                }
            }
        }

        btnMarkAll.setOnClickListener {
            ioPool.execute {
                runCatching { SupabaseHubClient.markAllNotificationsRead(activity) }
                activity.runOnUiThread {
                    onUnreadCountUpdated(0)
                    Toast.makeText(activity, "已全部标为已读 ✨", Toast.LENGTH_SHORT).show()
                    reloadList()
                }
            }
        }

        reloadList()
        dialog.setContentView(card)
        val screenW = activity.resources.displayMetrics.widthPixels
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((screenW * 0.90f).toInt().coerceAtMost(dp(480)), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    /**
     * 3. 📘 内置紫韵手账风 Markdown 说明书阅读器（Markwon 渲染 + 代码块一键复制）
     */
    fun showMarkdownReaderDialog(
        activity: Activity,
        title: String,
        markdownContent: String,
        subtitle: String,
        canEditOrDelete: Boolean = false,
        onEdit: (() -> Unit)? = null,
        onDelete: (() -> Unit)? = null
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val dialog = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(activity, R.color.purple_bg_page))
        }

        // 顶栏
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            elevation = dp(2).toFloat()
        }
        val btnBack = MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "返回"
            isAllCaps = false
            textSize = 13f
            cornerRadius = dp(18)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
            setOnClickListener { dialog.dismiss() }
        }
        topBar.addView(btnBack)

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(8)
            }
        }
        titleCol.addView(TextView(activity).apply {
            text = "📘 $title"
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            maxLines = 1
        })
        titleCol.addView(TextView(activity).apply {
            text = subtitle
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
        })
        topBar.addView(titleCol)

        if (canEditOrDelete && onEdit != null) {
            topBar.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "编辑"
                isAllCaps = false
                textSize = 12f
                cornerRadius = dp(16)
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
                setOnClickListener {
                    dialog.dismiss()
                    onEdit()
                }
            })
        }
        if (canEditOrDelete && onDelete != null) {
            topBar.addView(MaterialButton(activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = "删除"
                isAllCaps = false
                textSize = 12f
                setTextColor(Color.parseColor("#DC2626"))
                cornerRadius = dp(16)
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply {
                    marginStart = dp(6)
                }
                setOnClickListener {
                    AlertDialog.Builder(activity)
                        .setTitle("删除这份说明书？")
                        .setMessage("删除后无法恢复，确定删除《$title》吗？")
                        .setPositiveButton("确定删除") { _, _ ->
                            dialog.dismiss()
                            onDelete()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                }
            })
        }
        root.addView(topBar)

        // Markdown 渲染正文区
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val bodyContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        val docCard = MaterialCardView(activity).apply {
            radius = dp(20).toFloat()
            setCardBackgroundColor(Color.WHITE)
            strokeColor = ContextCompat.getColor(activity, R.color.purple_card_stroke)
            strokeWidth = dp(1)
            cardElevation = 0f
        }
        val tvMd = TextView(activity).apply {
            textSize = 15f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setLineSpacing(dp(4).toFloat(), 1.15f)
            setTextIsSelectable(true)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val markwon = Markwon.builder(activity)
            .usePlugin(ImagesPlugin.create())
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(activity))
            .usePlugin(TaskListPlugin.create(activity))
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureTheme(builder: MarkwonTheme.Builder) {
                    builder
                        .headingBreakColor(ContextCompat.getColor(activity, R.color.purple_card_stroke))
                        .blockQuoteColor(ContextCompat.getColor(activity, R.color.purple_primary))
                        .blockQuoteWidth(dp(4))
                        .codeBackgroundColor(ContextCompat.getColor(activity, R.color.purple_soft_fill))
                        .codeTextColor(ContextCompat.getColor(activity, R.color.purple_primary_dark))
                        .codeBlockBackgroundColor(Color.parseColor("#F5F0FF"))
                        .codeBlockMargin(dp(8))
                        .linkColor(ContextCompat.getColor(activity, R.color.purple_primary))
                }
            })
            .build()

        markwon.setMarkdown(tvMd, markdownContent)
        docCard.addView(tvMd)
        bodyContainer.addView(docCard)

        // 自动提取 Markdown 里的所有代码块，在底部提供一键复制按钮（极其方便她复制命令！）
        val codeBlocks = Regex("```[a-zA-Z0-9_-]*\\r?\\n([\\s\\S]*?)```")
            .findAll(markdownContent)
            .map { it.groupValues[1].trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (codeBlocks.isNotEmpty()) {
            bodyContainer.addView(TextView(activity).apply {
                text = "📋 文中命令 / 代码块一键复制"
                textSize = 13.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(activity, R.color.purple_primary_dark))
                setPadding(dp(4), dp(14), dp(4), dp(8))
            })
            codeBlocks.forEachIndexed { idx, snippet ->
                val btnCopy = MaterialButton(activity).apply {
                    val preview = snippet.lineSequence().firstOrNull()?.take(36) ?: snippet.take(36)
                    text = "复制片段 ${idx + 1}：$preview"
                    isAllCaps = false
                    textSize = 12.5f
                    setTextColor(Color.WHITE)
                    cornerRadius = dp(18)
                    backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(activity, R.color.purple_primary))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                    setOnClickListener {
                        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("code", snippet))
                        Toast.makeText(activity, "已复制到剪贴板 ✨", Toast.LENGTH_SHORT).show()
                    }
                }
                bodyContainer.addView(btnCopy)
            }
        }

        scroll.addView(bodyContainer)
        root.addView(scroll)

        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
    }

    /**
     * 4. 🔍 问题截图全屏双指缩放查看器
     */
    @SuppressLint("ClickableViewAccessibility")
    fun showZoomableImageDialog(activity: Activity, bitmap: Bitmap, caption: String = "") {
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }

        var scaleFactor = 1f
        var translateX = 0f
        var translateY = 0f
        val matrix = Matrix()
        var lastX = 0f
        var lastY = 0f
        var dragging = false

        val imgView = ImageView(activity).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val scaleDetector = ScaleGestureDetector(
            activity,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1f, 5f)
                    if (scaleFactor <= 1.02f) {
                        scaleFactor = 1f
                        translateX = 0f
                        translateY = 0f
                        imgView.scaleType = ImageView.ScaleType.FIT_CENTER
                    } else {
                        imgView.scaleType = ImageView.ScaleType.MATRIX
                        applyMatrix(imgView, bitmap, matrix, scaleFactor, translateX, translateY)
                    }
                    return true
                }
            }
        )

        imgView.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.x
                    lastY = ev.y
                    dragging = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging && scaleFactor > 1.02f && !scaleDetector.isInProgress) {
                        translateX += (ev.x - lastX)
                        translateY += (ev.y - lastY)
                        lastX = ev.x
                        lastY = ev.y
                        applyMatrix(imgView, bitmap, matrix, scaleFactor, translateX, translateY)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            true
        }

        root.addView(imgView)

        if (caption.isNotBlank()) {
            root.addView(TextView(activity).apply {
                text = caption
                setTextColor(Color.WHITE)
                textSize = 13.5f
                setBackgroundColor(Color.argb(150, 20, 12, 32))
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            })
        }

        val btnClose = MaterialButton(activity).apply {
            text = "✕ 关闭"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.argb(175, 147, 51, 234))
            cornerRadius = dp(20)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(38),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(24)
                marginEnd = dp(16)
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(btnClose)

        dialog.setContentView(root)
        dialog.show()
    }

    private fun applyMatrix(
        imgView: ImageView,
        bitmap: Bitmap,
        matrix: Matrix,
        scaleFactor: Float,
        dx: Float,
        dy: Float
    ) {
        val vw = imgView.width.toFloat().coerceAtLeast(1f)
        val vh = imgView.height.toFloat().coerceAtLeast(1f)
        val bw = bitmap.width.toFloat().coerceAtLeast(1f)
        val bh = bitmap.height.toFloat().coerceAtLeast(1f)
        val baseScale = minOf(vw / bw, vh / bh)
        val totalScale = baseScale * scaleFactor
        matrix.reset()
        matrix.postScale(totalScale, totalScale)
        matrix.postTranslate(
            (vw - bw * totalScale) / 2f + dx,
            (vh - bh * totalScale) / 2f + dy
        )
        imgView.imageMatrix = matrix
    }
}
