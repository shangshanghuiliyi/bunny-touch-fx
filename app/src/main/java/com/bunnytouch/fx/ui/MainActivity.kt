package com.bunnytouch.fx.ui

import android.Manifest
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.bunnytouch.fx.BuildConfig
import com.bunnytouch.fx.R
import com.bunnytouch.fx.config.BunnyPrefs
import com.bunnytouch.fx.config.EffectSettings
import com.bunnytouch.fx.databinding.ActivityMainBinding
import com.bunnytouch.fx.hub.HubDialogs
import com.bunnytouch.fx.hub.HubSession
import com.bunnytouch.fx.hub.SupabaseHubClient
import com.bunnytouch.fx.hub.TopicDetailActivity
import com.bunnytouch.fx.hub.TopicItem
import com.bunnytouch.fx.service.BunnyOverlayService
import com.bunnytouch.fx.update.UpdateManager
import com.google.android.material.card.MaterialCardView
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * 冰南&RosyClick 主界面：
 * - 自适应双栏导航：平板横屏自动切换为左侧手账侧边栏，手机竖屏自动使用顶部手账胶囊导航；
 * - Tab 1【💜 点击特效】：悬浮窗/Shizuku 权限卡、大开关、防窥暂停、主题切换、免权限预览、参数调节与平板校准；
 * - Tab 2【📁 专属文件盒】：双人私有云 Topic 留档空间（MD 说明书阅读、50MB 文件/APK 直装、问题截图与评论）；
 * - 全局【🔔 小铃铛】：对方账号有任何新动态时实时显示未读红点数字，点击直达对应 Topic/说明书。
 */
class MainActivity : AppCompatActivity(), BunnyPrefs.StateObserver {

    companion object {
        private const val REQUEST_CODE_SHIZUKU = 1001
        private const val REQUEST_CODE_NOTIFICATIONS = 1002
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

        private const val TAB_EFFECTS = 0
        private const val TAB_HUB = 1

        private const val FILTER_ALL = "all"
        private const val FILTER_ACTIVE = "active"
        private const val FILTER_ARCHIVED = "archived"
    }

    private lateinit var binding: ActivityMainBinding
    private val hubIoPool = Executors.newCachedThreadPool()

    private var currentSettings: EffectSettings = EffectSettings()
    private var suppressUiEvents = false
    private var shouldCheckUpdateOnOpen = true
    private var jumpingToPermissionScreen = false
    private var isWelcomeDialogShowing = false

    private var activeTab: Int = TAB_EFFECTS
    private var activeThemeCategory: String = BunnyPrefs.CAT_LUSI
    private var activeFilter: String = FILTER_ALL
    private var searchQuery: String = ""
    private var cachedTopics: List<TopicItem> = emptyList()
    private var isLoadingTopics: Boolean = false

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE_SHIZUKU) {
                runOnUiThread {
                    refreshPermissionCards()
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        Toast.makeText(this, "Shizuku 授权成功！可以开启特效啦 💜", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "未授予 Shizuku 权限，请在弹窗中点击允许", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { refreshPermissionCards() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { refreshPermissionCards() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentSettings = BunnyPrefs.load(this)

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
        Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        BunnyPrefs.addObserver(this)

        setupPreviewArea()
        setupButtons()
        setupHubNavigationAndControls()
        setupControlsFromSettings(currentSettings)
        bindSettingControlListeners()
        requestNotificationPermissionIfNeeded()

        val subtitle = "v${BuildConfig.VERSION_NAME} · 华为平板 HarmonyOS 4.x 专版"
        binding.tvHeaderSubtitle.text = subtitle
        binding.tvSideSubtitle.text = "v${BuildConfig.VERSION_NAME} · 双人专属版"

        applyAdaptiveLayout()
        renderIdentityUi()
        switchToTab(TAB_EFFECTS, promptLoginIfNeeded = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAdaptiveLayout()
    }

    override fun onStart() {
        super.onStart()
        // 新用户首次打开先展示专属欢迎弹窗（关闭后永久不再显示），再进行远程更新检查
        if (!BunnyPrefs.hasShownWelcome(this)) {
            showFirstTimeWelcomeDialog()
        } else if (shouldCheckUpdateOnOpen && UpdateManager.pendingInstallApkFile == null) {
            shouldCheckUpdateOnOpen = false
            UpdateManager.checkForUpdateInActivity(this, manualTrigger = false)
        }
        jumpingToPermissionScreen = false
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionCards()
        renderRunningState(
            running = BunnyPrefs.isServiceRunning,
            paused = BunnyPrefs.isPrivacyPaused,
            deviceInfo = BunnyPrefs.detectedDeviceSummary
        )
        renderIdentityUi()

        // 只要已登录专属文件盒，每次回到前台自动同步 🔔 小铃铛未读红点数字
        if (SupabaseHubClient.getSavedSession(this) != null) {
            refreshUnreadBellCount()
            if (activeTab == TAB_HUB) {
                loadTopicsFromCloud(silent = cachedTopics.isNotEmpty())
            }
        }

        // 若用户刚从“允许安装未知应用”开关返回，自动继续安装已下载好的 APK
        val pendingApk = UpdateManager.pendingInstallApkFile
        if (pendingApk != null && pendingApk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                UpdateManager.installApk(this, pendingApk)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!jumpingToPermissionScreen && !isChangingConfigurations) {
            shouldCheckUpdateOnOpen = true
        }
    }

    override fun onDestroy() {
        BunnyPrefs.removeObserver(this)
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(shizukuBinderDeadListener) }
        super.onDestroy()
    }

    // ==================== 自适应平板侧边栏 & 顶部导航 ====================

    private fun applyAdaptiveLayout() {
        val isWideTablet = resources.configuration.screenWidthDp >= 680
        binding.layoutLeftSidebar.visibility = if (isWideTablet) View.VISIBLE else View.GONE
        binding.dividerSidebar.visibility = if (isWideTablet) View.VISIBLE else View.GONE
        binding.layoutTopNavBar.visibility = if (isWideTablet) View.GONE else View.VISIBLE
    }

    private fun setupHubNavigationAndControls() {
        // 顶部胶囊 & 侧边栏切换 Tab
        binding.btnTabEffects.setOnClickListener { switchToTab(TAB_EFFECTS) }
        binding.btnSideEffects.setOnClickListener { switchToTab(TAB_EFFECTS) }
        binding.btnTabHub.setOnClickListener { switchToTab(TAB_HUB, promptLoginIfNeeded = true) }
        binding.btnSideHub.setOnClickListener { switchToTab(TAB_HUB, promptLoginIfNeeded = true) }

        // 🔔 小铃铛消息提醒入口
        val openBellAction = View.OnClickListener {
            val session = SupabaseHubClient.getSavedSession(this)
            if (session == null) {
                HubDialogs.showHubLoginDialog(this, allowCancel = true) {
                    renderIdentityUi()
                    refreshUnreadBellCount()
                    openNotificationsInbox()
                }
            } else {
                openNotificationsInbox()
            }
        }
        binding.btnTopBell.setOnClickListener(openBellAction)
        binding.cardSideBell.setOnClickListener(openBellAction)

        // 当前身份卡 / 切换账号
        val identityAction = View.OnClickListener { showIdentityManageDialog() }
        binding.btnTopIdentity.setOnClickListener(identityAction)
        binding.cardSideIdentity.setOnClickListener(identityAction)

        // 侧边栏检查更新
        binding.btnSideCheckUpdate.setOnClickListener {
            UpdateManager.checkForUpdateInActivity(this, manualTrigger = true)
        }

        // 文件盒顶部操作：刷新 / 新建 Topic
        binding.btnRefreshTopics.setOnClickListener {
            ensureLoggedInThen {
                loadTopicsFromCloud(silent = false)
                refreshUnreadBellCount()
            }
        }
        binding.btnNewTopic.setOnClickListener {
            ensureLoggedInThen { showCreateTopicDialog() }
        }

        // 状态筛选胶囊
        binding.btnFilterAll.setOnClickListener { selectTopicFilter(FILTER_ALL) }
        binding.btnFilterActive.setOnClickListener { selectTopicFilter(FILTER_ACTIVE) }
        binding.btnFilterArchived.setOnClickListener { selectTopicFilter(FILTER_ARCHIVED) }

        // 全局实时搜索
        binding.etTopicSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                renderTopicList()
            }
        })
    }

    private fun switchToTab(tab: Int, promptLoginIfNeeded: Boolean = false) {
        activeTab = tab
        val isEffects = tab == TAB_EFFECTS
        binding.rootScrollView.visibility = if (isEffects) View.VISIBLE else View.GONE
        binding.containerHubPage.visibility = if (isEffects) View.GONE else View.VISIBLE

        val purplePrimary = ContextCompat.getColor(this, R.color.purple_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val textPrimary = ContextCompat.getColor(this, R.color.text_primary)
        val white = ContextCompat.getColor(this, R.color.white)

        // 同步手机顶部胶囊高亮
        binding.btnTabEffects.backgroundTintList = ColorStateList.valueOf(if (isEffects) purplePrimary else Color.TRANSPARENT)
        binding.btnTabEffects.setTextColor(if (isEffects) white else textSecondary)
        binding.btnTabHub.backgroundTintList = ColorStateList.valueOf(if (!isEffects) purplePrimary else Color.TRANSPARENT)
        binding.btnTabHub.setTextColor(if (!isEffects) white else textSecondary)

        // 同步平板侧边栏高亮
        binding.btnSideEffects.backgroundTintList = ColorStateList.valueOf(if (isEffects) purplePrimary else Color.TRANSPARENT)
        binding.btnSideEffects.setTextColor(if (isEffects) white else textPrimary)
        binding.btnSideHub.backgroundTintList = ColorStateList.valueOf(if (!isEffects) purplePrimary else Color.TRANSPARENT)
        binding.btnSideHub.setTextColor(if (!isEffects) white else textPrimary)

        if (!isEffects) {
            val session = SupabaseHubClient.getSavedSession(this)
            if (session == null) {
                binding.containerTopicList.removeAllViews()
                binding.tvHubStatusHint.visibility = View.VISIBLE
                binding.tvHubStatusHint.text = "点击右上角头像或下方按钮登录后，即可进入工单历史记录 💜"
                if (promptLoginIfNeeded) {
                    HubDialogs.showHubLoginDialog(this, allowCancel = true) {
                        renderIdentityUi()
                        loadTopicsFromCloud(silent = false)
                        refreshUnreadBellCount()
                    }
                }
            } else {
                loadTopicsFromCloud(silent = cachedTopics.isNotEmpty())
                refreshUnreadBellCount()
            }
        }
    }

    private fun ensureLoggedInThen(action: (HubSession) -> Unit) {
        val session = SupabaseHubClient.getSavedSession(this)
        if (session != null) {
            action(session)
        } else {
            HubDialogs.showHubLoginDialog(this, allowCancel = true) { logged ->
                renderIdentityUi()
                refreshUnreadBellCount()
                action(logged)
            }
        }
    }

    private fun renderIdentityUi() {
        val session = SupabaseHubClient.getSavedSession(this)
        if (session == null) {
            binding.ivTopAvatar.setImageResource(R.drawable.ic_launcher_rosy)
            binding.tvTopUserName.text = "登录"
            binding.ivSideAvatar.setImageResource(R.drawable.ic_launcher_rosy)
            binding.tvSideUserName.text = "未登录工单区"
            binding.tvSideUserHint.text = "点此选身份输入暗号"
            updateBellBadges(0)
        } else {
            val avatarRes = HubDialogs.avatarResOf(session.memberKey)
            binding.ivTopAvatar.setImageResource(avatarRes)
            binding.tvTopUserName.text = if (session.memberKey == HubSession.MEMBER_BINGNAN) "冰南" else "zzy"
            binding.ivSideAvatar.setImageResource(avatarRes)
            binding.tvSideUserName.text = session.displayName
            binding.tvSideUserHint.text = "工单区已在线 · 点此切换"
        }
    }

    private fun showIdentityManageDialog() {
        val session = SupabaseHubClient.getSavedSession(this)
        if (session == null) {
            HubDialogs.showHubLoginDialog(this, allowCancel = true) {
                renderIdentityUi()
                refreshUnreadBellCount()
                if (activeTab == TAB_HUB) loadTopicsFromCloud(silent = false)
            }
            return
        }

        val otherName = HubSession.displayNameOf(session.otherMemberKey)
        AlertDialog.Builder(this)
            .setTitle("当前身份：${session.displayName}")
            .setMessage("你当前正以【${session.displayName}】身份登录工单历史记录。\n\n• 你发出的新工单、MD 说明书、文件和截图，会自动提醒【$otherName】的小铃铛 🔔。\n• 每人只能删除自己发布的内容，安全防误删。")
            .setPositiveButton("切换账号身份") { _, _ ->
                HubDialogs.showHubLoginDialog(this, allowCancel = true) {
                    cachedTopics = emptyList()
                    renderIdentityUi()
                    refreshUnreadBellCount()
                    if (activeTab == TAB_HUB) loadTopicsFromCloud(silent = false)
                }
            }
            .setNegativeButton("关闭", null)
            .setNeutralButton("退出登录") { _, _ ->
                SupabaseHubClient.clearSession(this)
                cachedTopics = emptyList()
                renderIdentityUi()
                if (activeTab == TAB_HUB) {
                    binding.containerTopicList.removeAllViews()
                    binding.tvHubStatusHint.visibility = View.VISIBLE
                    binding.tvHubStatusHint.text = "已退出工单历史记录登录，点击头像可重新登录 💜"
                }
                Toast.makeText(this, "已退出工单历史记录", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun refreshUnreadBellCount() {
        if (SupabaseHubClient.getSavedSession(this) == null) {
            updateBellBadges(0)
            return
        }
        hubIoPool.execute {
            val count = SupabaseHubClient.getUnreadCount(this)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    updateBellBadges(count)
                }
            }
        }
    }

    private fun updateBellBadges(unreadCount: Int) {
        val label = if (unreadCount > 99) "99+" else unreadCount.toString()
        val vis = if (unreadCount > 0) View.VISIBLE else View.GONE
        binding.tvTopUnreadBadge.text = label
        binding.tvTopUnreadBadge.visibility = vis
        binding.tvSidebarUnreadBadge.text = label
        binding.tvSidebarUnreadBadge.visibility = vis
    }

    private fun openNotificationsInbox() {
        HubDialogs.showNotificationsInboxDialog(
            activity = this,
            onOpenTopicOrGuide = { topicId, guideId ->
                openTopicDetail(topicId, guideId)
            },
            onUnreadCountUpdated = { unread ->
                updateBellBadges(unread)
            }
        )
    }

    private fun openTopicDetail(topicId: String, openGuideId: String? = null) {
        val intent = Intent(this, TopicDetailActivity::class.java).apply {
            putExtra(TopicDetailActivity.EXTRA_TOPIC_ID, topicId)
            if (!openGuideId.isNullOrBlank()) {
                putExtra(TopicDetailActivity.EXTRA_OPEN_GUIDE_ID, openGuideId)
            }
        }
        startActivity(intent)
    }

    // ==================== Topic 列表加载、筛选与新建 ====================

    private fun selectTopicFilter(filter: String) {
        activeFilter = filter
        val purplePrimary = ContextCompat.getColor(this, R.color.purple_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.text_secondary)
        val white = ContextCompat.getColor(this, R.color.white)

        val pairs = listOf(
            binding.btnFilterAll to FILTER_ALL,
            binding.btnFilterActive to FILTER_ACTIVE,
            binding.btnFilterArchived to FILTER_ARCHIVED
        )
        for ((btn, key) in pairs) {
            val selected = key == filter
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) purplePrimary else Color.TRANSPARENT)
            btn.setTextColor(if (selected) white else textSecondary)
        }
        renderTopicList()
    }

    private fun loadTopicsFromCloud(silent: Boolean = false) {
        if (isLoadingTopics) return
        isLoadingTopics = true
        if (!silent) {
            binding.tvHubStatusHint.visibility = View.VISIBLE
            binding.tvHubStatusHint.text = "正在从云端同步工单历史记录..."
        }
        hubIoPool.execute {
            try {
                val topics = SupabaseHubClient.listTopicsWithStats(this)
                runOnUiThread {
                    isLoadingTopics = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    cachedTopics = topics
                    renderTopicList()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    isLoadingTopics = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (cachedTopics.isEmpty()) {
                        binding.tvHubStatusHint.visibility = View.VISIBLE
                        binding.tvHubStatusHint.text = "同步失败：${e.message}\n请检查网络后点上方【刷新】重试"
                    } else {
                        Toast.makeText(this, "同步失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun renderTopicList() {
        val container = binding.containerTopicList
        container.removeAllViews()

        val q = searchQuery.lowercase()
        val filtered = cachedTopics.filter { t ->
            val matchStatus = when (activeFilter) {
                FILTER_ACTIVE -> !t.isArchived
                FILTER_ARCHIVED -> t.isArchived
                else -> true
            }
            val matchQuery = q.isBlank() ||
                t.title.lowercase().contains(q) ||
                t.description.lowercase().contains(q) ||
                t.searchableExtras.lowercase().contains(q)
            matchStatus && matchQuery
        }

        if (filtered.isEmpty()) {
            binding.tvHubStatusHint.visibility = View.VISIBLE
            binding.tvHubStatusHint.text = if (cachedTopics.isEmpty()) {
                "还没有创建任何工单哦~\n点击右上角【+ 新建工单】开始留档第一个文档或教程吧 💜"
            } else {
                "当前筛选或搜索条件下没有找到匹配的工单 🔎"
            }
            return
        }

        binding.tvHubStatusHint.visibility = View.GONE
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        for (topic in filtered) {
            val card = MaterialCardView(this).apply {
                radius = dp(20).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(Color.WHITE)
                strokeColor = ContextCompat.getColor(
                    this@MainActivity,
                    if (topic.hasUnread) R.color.purple_primary else R.color.purple_card_stroke
                )
                strokeWidth = dp(if (topic.hasUnread) 2 else 1)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
                setOnClickListener { openTopicDetail(topic.id) }
            }

            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(15), dp(13), dp(15), dp(13))
            }
            card.addView(box)

            // 顶部标签行：置顶 / 进行中或已留档 / 未读红点 + 创建人头像与时间
            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val badgesWrap = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            if (topic.isPinned) {
                badgesWrap.addView(buildTagPill("📌 置顶", "#F3E8FF", "#7E22CE"))
            }
            if (topic.isArchived) {
                badgesWrap.addView(buildTagPill("📦 已留档", "#EFEAF5", "#6F567A"))
            } else {
                badgesWrap.addView(buildTagPill("✨ 进行中", "#E7F9EF", "#1F8A54"))
            }
            if (topic.hasUnread) {
                badgesWrap.addView(buildTagPill("● 有新动态", "#FFE8EE", "#E11D48"))
            }
            topRow.addView(badgesWrap)

            val avatar = ImageView(this).apply {
                setImageResource(HubDialogs.avatarResOf(topic.createdBy))
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                    marginEnd = dp(5)
                }
            }
            topRow.addView(avatar)

            topRow.addView(TextView(this).apply {
                text = "${HubSession.displayNameOf(topic.createdBy)} · ${SupabaseHubClient.formatFriendlyTime(topic.updatedAt)}"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            })
            box.addView(topRow)

            // Topic 标题
            box.addView(TextView(this).apply {
                text = topic.title
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setPadding(0, dp(7), 0, dp(3))
            })

            // Topic 简介
            if (topic.description.isNotBlank()) {
                box.addView(TextView(this).apply {
                    text = topic.description
                    textSize = 13f
                    maxLines = 2
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                })
            }

            // 底部统计条
            val bottomRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, 0)
            }
            bottomRow.addView(TextView(this).apply {
                text = "📘 ${topic.guideCount} 份说明   ·   📎 ${topic.fileCount} 个文件   ·   💬 ${topic.commentCount} 条互动"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.purple_primary_dark))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            bottomRow.addView(TextView(this).apply {
                text = "进入 ›"
                textSize = 12.5f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.purple_primary))
            })
            box.addView(bottomRow)

            container.addView(card)
        }
    }

    private fun buildTagPill(textStr: String, bgHex: String, textHex: String): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            text = textStr
            textSize = 10.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(textHex))
            setPadding((7 * d).toInt(), (2 * d).toInt(), (7 * d).toInt(), (2 * d).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 99f * d
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (5 * d).toInt() }
        }
    }

    private fun showCreateTopicDialog() {
        val d = resources.displayMetrics.density
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * d).toInt(), (12 * d).toInt(), (20 * d).toInt(), (4 * d).toInt())
        }
        val etTitle = EditText(this).apply {
            hint = "工单标题（例如：华为平板激活教程与工具）"
            textSize = 14.5f
        }
        val etDesc = EditText(this).apply {
            hint = "工单简介（说明这里放什么文件或需求，可留空）"
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            textSize = 13.5f
        }
        wrap.addView(etTitle)
        wrap.addView(etDesc)

        AlertDialog.Builder(this)
            .setTitle("🐰 新建工单")
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("立即创建") { _, _ ->
                val title = etTitle.text?.toString()?.trim().orEmpty()
                val desc = etDesc.text?.toString()?.trim().orEmpty()
                if (title.isBlank()) {
                    Toast.makeText(this, "请先给工单起个名字哦~", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Toast.makeText(this, "正在创建并通知对方...", Toast.LENGTH_SHORT).show()
                hubIoPool.execute {
                    try {
                        val created = SupabaseHubClient.createTopic(this, title, desc)
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            Toast.makeText(this, "已创建《${created.title}》💜", Toast.LENGTH_SHORT).show()
                            loadTopicsFromCloud(silent = true)
                            openTopicDetail(created.id)
                        }
                    } catch (e: Throwable) {
                        runOnUiThread {
                            Toast.makeText(this, "创建失败：${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .show()
    }

    // ==================== 首次欢迎弹窗 ====================

    private fun showFirstTimeWelcomeDialog() {
        if (isWelcomeDialogShowing || isFinishing || isDestroyed) return
        isWelcomeDialogShowing = true

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_welcome, null)
        dialog.setContentView(view)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)

        val screenW = resources.displayMetrics.widthPixels
        val maxDialogW = (440 * resources.displayMetrics.density).toInt()
        val targetW = (screenW * 0.86f).toInt().coerceAtMost(maxDialogW)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(targetW, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        dialog.setOnDismissListener {
            isWelcomeDialogShowing = false
            BunnyPrefs.markWelcomeShown(this)
            if (shouldCheckUpdateOnOpen && UpdateManager.pendingInstallApkFile == null) {
                shouldCheckUpdateOnOpen = false
                UpdateManager.checkForUpdateInActivity(this, manualTrigger = false)
            }
        }

        view.findViewById<View>(R.id.btnWelcomeClose).setOnClickListener {
            BunnyPrefs.markWelcomeShown(this)
            dialog.dismiss()
        }

        dialog.show()
    }

    // ==================== 点击特效模块（保持完整功能） ====================

    private fun setupPreviewArea() {
        binding.previewEffectView.apply {
            interactivePreview = true
            effectSettings = currentSettings
            onPreviewTapListener = {
                binding.tvPreviewWatermark.animate()
                    .alpha(0.32f)
                    .setDuration(220)
                    .start()
            }
        }
    }

    private fun setupButtons() {
        binding.btnCheckUpdate.setOnClickListener {
            UpdateManager.checkForUpdateInActivity(this, manualTrigger = true)
        }

        fun selectTheme(style: String) {
            val updated = currentSettings.copy(themeStyle = style)
            activeThemeCategory = BunnyPrefs.categoryOfTheme(style)
            saveAndSyncSettings(updated)
            applyThemePalette(updated.themeStyle)
            binding.previewEffectView.triggerTapLocal(
                binding.previewEffectView.width * 0.5f,
                binding.previewEffectView.height * 0.55f
            )
        }
        // 一级主题分类目录切换
        binding.btnCatLusi.setOnClickListener {
            activeThemeCategory = BunnyPrefs.CAT_LUSI
            renderThemeCategoryTabs()
        }
        binding.btnCatHp.setOnClickListener {
            activeThemeCategory = BunnyPrefs.CAT_HP
            renderThemeCategoryTabs()
        }
        binding.btnCatOther.setOnClickListener {
            activeThemeCategory = BunnyPrefs.CAT_OTHER
            renderThemeCategoryTabs()
        }

        // 赵露思主题目录
        binding.btnThemeLusiXmasCycle.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_XMAS_CYCLE) }
        binding.btnThemeLusiXmas1.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_XMAS_1) }
        binding.btnThemeLusiXmas2.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_XMAS_2) }
        binding.btnThemeLusiXmas3.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_XMAS_3) }
        binding.btnThemeLusiXmas4.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_XMAS_4) }
        binding.btnThemePurpleLusi.setOnClickListener { selectTheme(BunnyPrefs.THEME_PURPLE_LUSI) }
        binding.btnThemeLusiWink.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_WINK) }
        binding.btnThemeLusiHood.setOnClickListener { selectTheme(BunnyPrefs.THEME_LUSI_HOOD) }

        // 哈利波特主题目录
        binding.btnThemeHpHermione.setOnClickListener { selectTheme(BunnyPrefs.THEME_HP_HERMIONE) }
        binding.btnThemeHpHarry.setOnClickListener { selectTheme(BunnyPrefs.THEME_HP_HARRY) }

        // 其他主题目录
        binding.btnThemePinkBunny.setOnClickListener { selectTheme(BunnyPrefs.THEME_PINK_BUNNY) }

        binding.btnGrantOverlay.setOnClickListener { openOverlayPermissionSettings() }
        binding.btnGrantShizuku.setOnClickListener { handleShizukuActionClick() }

        binding.btnToggleMaster.setOnClickListener {
            if (BunnyPrefs.isServiceRunning) {
                BunnyOverlayService.stop(this)
            } else {
                tryStartBunnyEffect()
            }
        }

        binding.btnQuickPause.setOnClickListener {
            if (BunnyPrefs.isServiceRunning) {
                BunnyOverlayService.togglePause(this)
            }
        }

        binding.btnAutoCalibrate.setOnClickListener {
            if (!BunnyPrefs.isServiceRunning) {
                Toast.makeText(
                    this,
                    "请先点击上方【开启特效】，再进行 2 步点击自动校准哦 🎯",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            CalibrationDialog(this) {
                currentSettings = BunnyPrefs.load(this)
                setupControlsFromSettings(currentSettings)
            }.show()
        }

        binding.btnResetCalibration.setOnClickListener {
            val reset = currentSettings.copy(
                autoAlignAspect = true,
                swapXY = false,
                invertX = false,
                invertY = false
            )
            saveAndSyncSettings(reset)
            setupControlsFromSettings(reset)
            Toast.makeText(this, "已恢复默认自动横竖屏映射参数", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupControlsFromSettings(s: EffectSettings) {
        suppressUiEvents = true
        try {
            val snappedSize = ((s.sizeScale * 20f).roundToInt() / 20f).coerceIn(0.65f, 1.75f)
            val snappedOpacity = ((s.opacity * 50f).roundToInt() / 50f).coerceIn(0.30f, 1.00f)
            val snappedDuration = (((s.durationMs - 450) / 30.0).roundToInt() * 30 + 450).coerceIn(450, 1170)

            binding.sliderSize.value = snappedSize
            binding.sliderOpacity.value = snappedOpacity
            binding.sliderDuration.value = snappedDuration.toFloat()

            binding.switchTrail.isChecked = s.trailEnabled
            binding.switchHighContrast.isChecked = s.highContrastHalo
            binding.switchAutoAlign.isChecked = s.autoAlignAspect
            binding.switchSwapXY.isChecked = s.swapXY
            binding.switchInvertX.isChecked = s.invertX
            binding.switchInvertY.isChecked = s.invertY

            updateSliderLabels(snappedSize, snappedOpacity, snappedDuration)
            binding.previewEffectView.effectSettings = s
            activeThemeCategory = BunnyPrefs.categoryOfTheme(s.themeStyle)
            applyThemePalette(s.themeStyle)
        } finally {
            suppressUiEvents = false
        }
    }

    private fun renderThemeCategoryTabs() {
        val style = currentSettings.themeStyle
        val activeTint = ContextCompat.getColor(
            this,
            when {
                activeThemeCategory == BunnyPrefs.CAT_HP -> R.color.hp_hermione_primary
                activeThemeCategory == BunnyPrefs.CAT_OTHER -> R.color.pink_primary
                BunnyPrefs.isXmasLusiTheme(style) -> R.color.xmas_primary
                else -> R.color.purple_primary
            }
        )
        val mutedText = ContextCompat.getColor(this, R.color.text_secondary)
        val white = ContextCompat.getColor(this, R.color.white)

        val tabs = listOf(
            binding.btnCatLusi to BunnyPrefs.CAT_LUSI,
            binding.btnCatHp to BunnyPrefs.CAT_HP,
            binding.btnCatOther to BunnyPrefs.CAT_OTHER
        )
        for ((btn, cat) in tabs) {
            val selected = cat == activeThemeCategory
            btn.backgroundTintList = ColorStateList.valueOf(if (selected) activeTint else Color.TRANSPARENT)
            btn.setTextColor(if (selected) white else mutedText)
        }

        binding.groupCatLusi.visibility = if (activeThemeCategory == BunnyPrefs.CAT_LUSI) View.VISIBLE else View.GONE
        binding.groupCatHp.visibility = if (activeThemeCategory == BunnyPrefs.CAT_HP) View.VISIBLE else View.GONE
        binding.groupCatOther.visibility = if (activeThemeCategory == BunnyPrefs.CAT_OTHER) View.VISIBLE else View.GONE
    }

    private fun applyThemePalette(themeStyle: String) {
        val primaryColor = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(themeStyle) -> R.color.xmas_primary
                BunnyPrefs.isHermioneTheme(themeStyle) -> R.color.hp_hermione_primary
                BunnyPrefs.isHarryTheme(themeStyle) -> R.color.hp_harry_primary
                BunnyPrefs.isPurpleTheme(themeStyle) -> R.color.purple_primary
                else -> R.color.pink_primary
            }
        )
        val darkColor = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(themeStyle) -> R.color.xmas_primary_dark
                BunnyPrefs.isHermioneTheme(themeStyle) -> R.color.hp_hermione_primary_dark
                BunnyPrefs.isHarryTheme(themeStyle) -> R.color.hp_harry_primary_dark
                BunnyPrefs.isPurpleTheme(themeStyle) -> R.color.purple_primary_dark
                else -> R.color.pink_primary_dark
            }
        )
        val softColor = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(themeStyle) -> R.color.xmas_soft_fill
                BunnyPrefs.isHermioneTheme(themeStyle) -> R.color.hp_hermione_soft_fill
                BunnyPrefs.isHarryTheme(themeStyle) -> R.color.hp_harry_soft_fill
                BunnyPrefs.isPurpleTheme(themeStyle) -> R.color.purple_soft_fill
                else -> R.color.pink_soft_fill
            }
        )
        val pageBg = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(themeStyle) -> R.color.xmas_bg_page
                BunnyPrefs.isHermioneTheme(themeStyle) -> R.color.hp_hermione_bg_page
                BunnyPrefs.isHarryTheme(themeStyle) -> R.color.hp_harry_bg_page
                BunnyPrefs.isPurpleTheme(themeStyle) -> R.color.purple_bg_page
                else -> R.color.pink_bg_page
            }
        )
        val mutedText = ContextCompat.getColor(this, R.color.text_secondary)
        val white = ContextCompat.getColor(this, R.color.white)

        window.statusBarColor = pageBg
        binding.rootMainContainer.setBackgroundColor(pageBg)
        binding.rootScrollView.setBackgroundColor(pageBg)

        renderThemeCategoryTabs()

        val themeButtons = listOf(
            binding.btnThemeLusiXmasCycle to BunnyPrefs.THEME_LUSI_XMAS_CYCLE,
            binding.btnThemeLusiXmas1 to BunnyPrefs.THEME_LUSI_XMAS_1,
            binding.btnThemeLusiXmas2 to BunnyPrefs.THEME_LUSI_XMAS_2,
            binding.btnThemeLusiXmas3 to BunnyPrefs.THEME_LUSI_XMAS_3,
            binding.btnThemeLusiXmas4 to BunnyPrefs.THEME_LUSI_XMAS_4,
            binding.btnThemePurpleLusi to BunnyPrefs.THEME_PURPLE_LUSI,
            binding.btnThemeLusiWink to BunnyPrefs.THEME_LUSI_WINK,
            binding.btnThemeLusiHood to BunnyPrefs.THEME_LUSI_HOOD,
            binding.btnThemePinkBunny to BunnyPrefs.THEME_PINK_BUNNY,
            binding.btnThemeHpHermione to BunnyPrefs.THEME_HP_HERMIONE,
            binding.btnThemeHpHarry to BunnyPrefs.THEME_HP_HARRY
        )
        for ((btn, key) in themeButtons) {
            if (key == themeStyle) {
                btn.backgroundTintList = ColorStateList.valueOf(primaryColor)
                btn.setTextColor(white)
            } else {
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                btn.setTextColor(
                    if (key == BunnyPrefs.THEME_LUSI_XMAS_CYCLE) ContextCompat.getColor(this, R.color.xmas_primary_dark)
                    else mutedText
                )
            }
        }

        binding.tvPreviewWatermark.text = when {
            themeStyle == BunnyPrefs.THEME_LUSI_XMAS_CYCLE ->
                "🎄 连续点击立刻体验圣诞四款轮播（2常规→3Wink→4常规→1Wink）\n全程纯雪花 · 圣诞树 · 摇摆圣诞铃 + 初雪暖金丝滑拖尾"
            BunnyPrefs.isXmasLusiTheme(themeStyle) ->
                "🎄 在此区域单点或连续点击（连点触发专属 Wink 眨眼！）\n搭配纯雪花 · 圣诞树 · 摇摆圣诞铃与初雪暖金拖尾"
            BunnyPrefs.isHermioneTheme(themeStyle) ->
                "🪄 在此区域用单指、多指点击或按住滑动\n立刻预览持魔杖 Q 版赫敏 + 璀璨星芒与柔金流光拖尾"
            BunnyPrefs.isHarryTheme(themeStyle) ->
                "⚡ 在此区域用单指、多指点击或按住滑动\n立刻预览蓝咖围巾哈利 + 银金新月/荧光浮泡与极光双轨拖尾"
            BunnyPrefs.isPurpleTheme(themeStyle) ->
                "💜 在此区域用单指、多指点击或按住滑动\n立刻预览Q版露思贴纸 + 可露丽小蛋糕/胖紫星粒子"
            else ->
                "🐰 在此区域用单指、多指点击或按住滑动\n立刻预览粉色小兔子 + 星星爱心特效"
        }
        binding.tvPreviewWatermark.setTextColor(primaryColor)

        val primaryTint = ColorStateList.valueOf(primaryColor)
        val softTint = ColorStateList.valueOf(softColor)
        binding.btnGrantOverlay.backgroundTintList = primaryTint
        binding.btnGrantShizuku.backgroundTintList = primaryTint
        binding.btnAutoCalibrate.backgroundTintList = primaryTint
        binding.btnCheckUpdate.setTextColor(darkColor)

        for (slider in listOf(binding.sliderSize, binding.sliderOpacity, binding.sliderDuration)) {
            slider.thumbTintList = primaryTint
            slider.trackActiveTintList = primaryTint
            slider.trackInactiveTintList = softTint
        }
        binding.tvSizeValue.setTextColor(darkColor)
        binding.tvOpacityValue.setTextColor(darkColor)
        binding.tvDurationValue.setTextColor(darkColor)

        renderRunningState(
            running = BunnyPrefs.isServiceRunning,
            paused = BunnyPrefs.isPrivacyPaused,
            deviceInfo = BunnyPrefs.detectedDeviceSummary
        )
    }

    private fun bindSettingControlListeners() {
        binding.sliderSize.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(sizeScale = value)
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.sliderOpacity.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(opacity = value)
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.sliderDuration.addOnChangeListener { _, value, _ ->
            if (suppressUiEvents) return@addOnChangeListener
            val updated = currentSettings.copy(durationMs = value.roundToInt())
            updateSliderLabels(updated.sizeScale, updated.opacity, updated.durationMs)
            saveAndSyncSettings(updated)
        }

        binding.switchTrail.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(trailEnabled = checked))
        }
        binding.switchHighContrast.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(highContrastHalo = checked))
        }
        binding.switchAutoAlign.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(autoAlignAspect = checked))
        }
        binding.switchSwapXY.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(swapXY = checked))
        }
        binding.switchInvertX.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(invertX = checked))
        }
        binding.switchInvertY.setOnCheckedChangeListener { _, checked ->
            if (!suppressUiEvents) saveAndSyncSettings(currentSettings.copy(invertY = checked))
        }
    }

    private fun saveAndSyncSettings(updated: EffectSettings) {
        currentSettings = updated
        binding.previewEffectView.effectSettings = updated
        BunnyPrefs.save(this, updated)
    }

    private fun updateSliderLabels(size: Float, opacity: Float, durationMs: Int) {
        val sizeDesc = when {
            size < 0.85f -> "小"
            size < 1.20f -> "中"
            size < 1.50f -> "大"
            else -> "超大"
        }
        binding.tvSizeValue.text = String.format("%s (%.2fx)", sizeDesc, size)
        binding.tvOpacityValue.text = "${(opacity * 100).roundToInt()}%"
        binding.tvDurationValue.text = "$durationMs ms"
    }

    private fun refreshPermissionCards() {
        val overlayGranted = Settings.canDrawOverlays(this)
        if (overlayGranted) {
            binding.tvOverlayStatus.text = "已授权 · 支持全屏透明零触摸拦截覆盖"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
            binding.btnGrantOverlay.text = "已开启"
            binding.btnGrantOverlay.isEnabled = false
            binding.btnGrantOverlay.alpha = 0.65f
        } else {
            binding.tvOverlayStatus.text = "未开启 · 点击右侧按钮找到“冰南&RosyClick”打开开关"
            binding.tvOverlayStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantOverlay.text = "去开启"
            binding.btnGrantOverlay.isEnabled = true
            binding.btnGrantOverlay.alpha = 1f
        }

        val shizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!shizukuRunning) {
            val installed = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) != null
            binding.tvShizukuStatus.text = if (installed) {
                "Shizuku 已安装但未启动 · 点击右侧打开并启动服务"
            } else {
                "未检测到 Shizuku 运行 · 请先安装并启动 Shizuku 应用"
            }
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantShizuku.text = if (installed) "打开 Shizuku" else "未启动"
            binding.btnGrantShizuku.isEnabled = true
            binding.btnGrantShizuku.alpha = 1f
            return
        }

        val shizukuGranted = try {
            !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (shizukuGranted) {
            val uidDesc = if (Shizuku.getUid() == 0) "Root (UID 0)" else "ADB Shell (UID 2000)"
            binding.tvShizukuStatus.text = "已就绪并授权 · $uidDesc"
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
            binding.btnGrantShizuku.text = "已授权"
            binding.btnGrantShizuku.isEnabled = false
            binding.btnGrantShizuku.alpha = 0.65f
        } else {
            binding.tvShizukuStatus.text = "Shizuku 正在运行 · 点击右侧按钮一键授予权限"
            binding.tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            binding.btnGrantShizuku.text = "一键授权"
            binding.btnGrantShizuku.isEnabled = true
            binding.btnGrantShizuku.alpha = 1f
        }
    }

    private fun openOverlayPermissionSettings() {
        jumpingToPermissionScreen = true
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        } catch (_: Throwable) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        }
    }

    private fun handleShizukuActionClick() {
        val running = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

        if (!running) {
            val launchIntent = packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            if (launchIntent != null) {
                startActivity(launchIntent)
            } else {
                Toast.makeText(
                    this,
                    "请先在平板上安装 Shizuku 应用并启动服务",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        if (Shizuku.isPreV11()) {
            Toast.makeText(this, "Shizuku 版本过旧，请升级至最新版 Shizuku", Toast.LENGTH_LONG).show()
            return
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
        }
    }

    private fun tryStartBunnyEffect() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先完成第 ① 步：开启悬浮窗权限", Toast.LENGTH_SHORT).show()
            openOverlayPermissionSettings()
            return
        }

        val shizukuRunning = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!shizukuRunning) {
            Toast.makeText(this, "请先完成第 ② 步：启动 Shizuku 服务", Toast.LENGTH_SHORT).show()
            handleShizukuActionClick()
            return
        }

        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "请在弹出的窗口中允许 Shizuku 授权", Toast.LENGTH_SHORT).show()
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU)
            return
        }

        BunnyOverlayService.start(this)
    }

    private fun renderRunningState(running: Boolean, paused: Boolean, deviceInfo: String) {
        val style = currentSettings.themeStyle
        val activeColor = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(style) -> R.color.xmas_primary
                BunnyPrefs.isHermioneTheme(style) -> R.color.hp_hermione_primary
                BunnyPrefs.isHarryTheme(style) -> R.color.hp_harry_primary
                BunnyPrefs.isPurpleTheme(style) -> R.color.purple_primary
                else -> R.color.pink_primary
            }
        )
        val runningColor = ContextCompat.getColor(
            this,
            when {
                BunnyPrefs.isXmasLusiTheme(style) -> R.color.xmas_primary_dark
                BunnyPrefs.isHermioneTheme(style) -> R.color.hp_hermione_primary_dark
                BunnyPrefs.isHarryTheme(style) -> R.color.hp_harry_primary_dark
                BunnyPrefs.isPurpleTheme(style) -> R.color.purple_primary_dark
                else -> R.color.pink_primary_dark
            }
        )
        val themeName = when {
            style == BunnyPrefs.THEME_LUSI_XMAS_CYCLE -> "圣诞露思四款轮播特效"
            BunnyPrefs.isXmasLusiTheme(style) -> "圣诞限定露思特效"
            BunnyPrefs.isHermioneTheme(style) -> "魔杖赫敏魔法特效"
            BunnyPrefs.isHarryTheme(style) -> "蓝咖哈利星月特效"
            BunnyPrefs.isPurpleTheme(style) -> "紫韵Q版露思特效"
            else -> "粉色小兔子特效"
        }

        if (running) {
            binding.btnToggleMaster.text = "关闭$themeName（运行中）"
            binding.btnToggleMaster.backgroundTintList = ColorStateList.valueOf(runningColor)
            binding.btnQuickPause.visibility = View.VISIBLE
            binding.btnQuickPause.setTextColor(runningColor)
            binding.btnQuickPause.text = if (paused) {
                "✨ 恢复显示$themeName（当前防窥暂停中）"
            } else {
                "🙈 临时暂停显示（切出游戏打字/输密码防窥）"
            }
            binding.tvRunningDeviceHint.text = if (deviceInfo.isNotBlank()) {
                "已连接触控硬件：$deviceInfo"
            } else {
                "全屏穿透运行中 · 可在通知栏或下拉控制中心随时关闭"
            }
        } else {
            binding.btnToggleMaster.text = "开启$themeName"
            binding.btnToggleMaster.backgroundTintList = ColorStateList.valueOf(activeColor)
            binding.btnQuickPause.visibility = View.GONE
            binding.tvRunningDeviceHint.text = "开启后可在通知栏或右上角下拉控制中心随时关闭/暂停"
        }
    }

    override fun onServiceStateChanged(running: Boolean, paused: Boolean, deviceInfo: String) {
        runOnUiThread {
            renderRunningState(running, paused, deviceInfo)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_CODE_NOTIFICATIONS
                )
            }
        }
    }
}
