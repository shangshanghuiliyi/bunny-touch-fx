package com.bunnytouch.fx.hub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 冰南&RosyClick 私有云端（Supabase 新加坡节点）全功能客户端：
 * - 真实 Supabase Auth JWT 登录与自动续期（仅限 zzy 与 冰南南南南 两个白名单账号）；
 * - Topic 增删改查、归档留存、置顶与全局搜索；
 * - 内置 Markdown 说明书创建/编辑/阅读/删除；
 * - 50MB 私有桶流式文件上传与带进度下载（支持 APK 一键安装与图片在线缩放查看）；
 * - 评论、提需求、1~4 张问题截图轻压缩上传与待解决/已解决状态；
 * - 任意一方产生新动态时自动向对方账号推送 🔔 小铃铛未读消息。
 */
object SupabaseHubClient {

    private const val SUPABASE_URL = "https://fytwbzrekkqccuuvjwsc.supabase.co"
    private const val PUBLISHABLE_KEY = "sb_publishable_RWWuNJ6_-I38oPIA9zxWPA_g8aXzqht"
    private const val STORAGE_BUCKET = "rosy-private-files"
    const val MAX_UPLOAD_BYTES = 200L * 1024L * 1024L // 200 MB（>42MB 自动透明分片存储，下载无缝还原原文件）
    private const val SINGLE_PART_LIMIT_BYTES = 42L * 1024L * 1024L
    private const val CHUNK_SIZE_BYTES = 40L * 1024L * 1024L
    private const val CHUNKED_PREFIX = "chunked:"

    private const val PREF_HUB = "rosy_hub_auth_prefs"
    private const val K_MEMBER = "member_key"
    private const val K_DISPLAY = "display_name"
    private const val K_UID = "user_id"
    private const val K_ACCESS = "access_token"
    private const val K_REFRESH = "refresh_token"
    private const val K_EXPIRES = "expires_at_sec"

    // 内存缓存私有截图缩略图，避免反复拉取（最多缓存 ~16MB）
    private val imageCache = object : LruCache<String, Bitmap>(16 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun getSavedSession(context: Context): HubSession? {
        val sp = context.applicationContext.getSharedPreferences(PREF_HUB, Context.MODE_PRIVATE)
        val member = sp.getString(K_MEMBER, null) ?: return null
        val uid = sp.getString(K_UID, null) ?: return null
        val access = sp.getString(K_ACCESS, null) ?: return null
        val refresh = sp.getString(K_REFRESH, null) ?: return null
        val display = sp.getString(K_DISPLAY, HubSession.displayNameOf(member)) ?: HubSession.displayNameOf(member)
        val expires = sp.getLong(K_EXPIRES, 0L)
        return HubSession(member, display, uid, access, refresh, expires)
    }

    fun clearSession(context: Context) {
        context.applicationContext.getSharedPreferences(PREF_HUB, Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    private fun saveSession(context: Context, session: HubSession) {
        context.applicationContext.getSharedPreferences(PREF_HUB, Context.MODE_PRIVATE)
            .edit()
            .putString(K_MEMBER, session.memberKey)
            .putString(K_DISPLAY, session.displayName)
            .putString(K_UID, session.userId)
            .putString(K_ACCESS, session.accessToken)
            .putString(K_REFRESH, session.refreshToken)
            .putLong(K_EXPIRES, session.expiresAtSec)
            .apply()
    }

    /**
     * 首次使用暗号登录（zzy -> zzy@rosyclick.app，冰南南南南 -> bingnan@rosyclick.app）
     */
    fun signInWithPasscode(context: Context, memberKey: String, passcode: String): HubSession {
        val email = if (memberKey == HubSession.MEMBER_BINGNAN) {
            "bingnan@rosyclick.app"
        } else {
            "zzy@rosyclick.app"
        }
        val payload = JSONObject()
            .put("email", email)
            .put("password", passcode.trim())
            .toString()

        val (code, body) = rawRequest(
            method = "POST",
            urlStr = "$SUPABASE_URL/auth/v1/token?grant_type=password",
            bearer = null,
            jsonBody = payload
        )
        if (code !in 200..299) {
            val msg = runCatching {
                val err = JSONObject(body)
                err.optString("error_description").ifBlank { err.optString("msg") }
            }.getOrDefault("")
            if (msg.contains("Invalid login", ignoreCase = true) || code == 400) {
                throw IllegalArgumentException("专属暗号不对哦，请再核对一下 6 位暗号~")
            }
            throw RuntimeException("登录失败 ($code): ${msg.ifBlank { body.take(120) }}")
        }

        val json = JSONObject(body)
        val access = json.getString("access_token")
        val refresh = json.getString("refresh_token")
        val expiresIn = json.optLong("expires_in", 3600L)
        val uid = json.getJSONObject("user").getString("id")
        val session = HubSession(
            memberKey = memberKey,
            displayName = HubSession.displayNameOf(memberKey),
            userId = uid,
            accessToken = access,
            refreshToken = refresh,
            expiresAtSec = (System.currentTimeMillis() / 1000L) + expiresIn - 60L
        )
        saveSession(context, session)
        return session
    }

    /**
     * 确保当前 JWT 有效（过期前自动无感刷新，用户永远无需二次输密码）
     */
    @Synchronized
    fun ensureValidSession(context: Context): HubSession {
        val current = getSavedSession(context)
            ?: throw IllegalStateException("尚未选择身份登录工单历史记录")
        val nowSec = System.currentTimeMillis() / 1000L
        if (nowSec < current.expiresAtSec) {
            return current
        }

        val payload = JSONObject().put("refresh_token", current.refreshToken).toString()
        val (code, body) = rawRequest(
            method = "POST",
            urlStr = "$SUPABASE_URL/auth/v1/token?grant_type=refresh_token",
            bearer = null,
            jsonBody = payload
        )
        if (code in 200..299) {
            val json = JSONObject(body)
            val refreshed = current.copy(
                accessToken = json.getString("access_token"),
                refreshToken = json.optString("refresh_token", current.refreshToken),
                expiresAtSec = nowSec + json.optLong("expires_in", 3600L) - 60L
            )
            saveSession(context, refreshed)
            return refreshed
        }
        return current
    }

    // ==================== Topic 列表、创建、归档、置顶、删除 ====================

    fun listTopicsWithStats(context: Context): List<TopicItem> {
        val session = ensureValidSession(context)
        val topicsRaw = restGet(
            session,
            "topics?select=*&order=is_pinned.desc,updated_at.desc"
        )
        val guidesRaw = restGet(session, "topic_guides?select=id,topic_id,title")
        val filesRaw = restGet(session, "topic_files?select=id,topic_id,file_name,purpose_note")
        val commentsRaw = restGet(session, "topic_comments?select=id,topic_id")
        val unreadNotifsRaw = restGet(
            session,
            "topic_notifications?select=topic_id&recipient=eq.${session.memberKey}&is_read=eq.false"
        )

        val guideCounts = HashMap<String, Int>()
        val extraSearch = HashMap<String, StringBuilder>()
        val gArr = JSONArray(guidesRaw)
        for (i in 0 until gArr.length()) {
            val o = gArr.getJSONObject(i)
            val tid = o.getString("topic_id")
            guideCounts[tid] = (guideCounts[tid] ?: 0) + 1
            extraSearch.getOrPut(tid) { StringBuilder() }.append(' ').append(o.optString("title"))
        }

        val fileCounts = HashMap<String, Int>()
        val fArr = JSONArray(filesRaw)
        for (i in 0 until fArr.length()) {
            val o = fArr.getJSONObject(i)
            val tid = o.getString("topic_id")
            fileCounts[tid] = (fileCounts[tid] ?: 0) + 1
            extraSearch.getOrPut(tid) { StringBuilder() }
                .append(' ').append(o.optString("file_name"))
                .append(' ').append(o.optString("purpose_note"))
        }

        val commentCounts = HashMap<String, Int>()
        val cArr = JSONArray(commentsRaw)
        for (i in 0 until cArr.length()) {
            val tid = cArr.getJSONObject(i).getString("topic_id")
            commentCounts[tid] = (commentCounts[tid] ?: 0) + 1
        }

        val unreadTopics = HashSet<String>()
        val nArr = JSONArray(unreadNotifsRaw)
        for (i in 0 until nArr.length()) {
            val tid = nArr.getJSONObject(i).optString("topic_id", "")
            if (tid.isNotBlank() && tid != "null") unreadTopics.add(tid)
        }

        val list = mutableListOf<TopicItem>()
        val tArr = JSONArray(topicsRaw)
        for (i in 0 until tArr.length()) {
            val o = tArr.getJSONObject(i)
            val id = o.getString("id")
            list.add(
                TopicItem(
                    id = id,
                    title = o.getString("title"),
                    description = o.optString("description", ""),
                    status = o.optString("status", "active"),
                    isPinned = o.optBoolean("is_pinned", false),
                    createdBy = o.optString("created_by", "zzy"),
                    authorUid = o.optString("author_uid", ""),
                    createdAt = o.optString("created_at", ""),
                    updatedAt = o.optString("updated_at", ""),
                    guideCount = guideCounts[id] ?: 0,
                    fileCount = fileCounts[id] ?: 0,
                    commentCount = commentCounts[id] ?: 0,
                    hasUnread = unreadTopics.contains(id),
                    searchableExtras = extraSearch[id]?.toString() ?: ""
                )
            )
        }
        return list
    }

    fun getTopic(context: Context, topicId: String): TopicItem? {
        val session = ensureValidSession(context)
        val raw = restGet(session, "topics?select=*&id=eq.$topicId")
        val arr = JSONArray(raw)
        if (arr.length() == 0) return null
        val o = arr.getJSONObject(0)
        return TopicItem(
            id = o.getString("id"),
            title = o.getString("title"),
            description = o.optString("description", ""),
            status = o.optString("status", "active"),
            isPinned = o.optBoolean("is_pinned", false),
            createdBy = o.optString("created_by", "zzy"),
            authorUid = o.optString("author_uid", ""),
            createdAt = o.optString("created_at", ""),
            updatedAt = o.optString("updated_at", "")
        )
    }

    fun createTopic(context: Context, title: String, description: String): TopicItem {
        val session = ensureValidSession(context)
        val body = JSONObject()
            .put("title", title.trim())
            .put("description", description.trim())
            .put("status", "active")
            .put("created_by", session.memberKey)
            .put("author_uid", session.userId)
            .toString()

        val resp = restPost(session, "topics", body)
        val o = JSONArray(resp).getJSONObject(0)
        val item = TopicItem(
            id = o.getString("id"),
            title = o.getString("title"),
            description = o.optString("description", ""),
            status = o.optString("status", "active"),
            isPinned = o.optBoolean("is_pinned", false),
            createdBy = o.optString("created_by", session.memberKey),
            authorUid = o.optString("author_uid", session.userId),
            createdAt = o.optString("created_at", ""),
            updatedAt = o.optString("updated_at", "")
        )
        pushNotificationToOther(
            session = session,
            topicId = item.id,
            guideId = null,
            actionType = "NEW_TOPIC",
            summary = "${session.displayName} 新建了工单《${item.title}》"
        )
        return item
    }

    fun updateTopicArchiveOrPin(
        context: Context,
        topic: TopicItem,
        newStatus: String? = null,
        newPinned: Boolean? = null,
        newTitle: String? = null,
        newDesc: String? = null
    ) {
        val session = ensureValidSession(context)
        val patch = JSONObject().put("updated_at", isoNowUtc())
        if (newStatus != null) patch.put("status", newStatus)
        if (newPinned != null) patch.put("is_pinned", newPinned)
        if (newTitle != null) patch.put("title", newTitle.trim())
        if (newDesc != null) patch.put("description", newDesc.trim())

        restPatch(session, "topics?id=eq.${topic.id}", patch.toString())

        if (newStatus != null && newStatus != topic.status) {
            val label = if (newStatus == "archived") "归档留存了" else "重新激活了"
            pushNotificationToOther(
                session = session,
                topicId = topic.id,
                guideId = null,
                actionType = "ARCHIVE",
                summary = "${session.displayName} ${label}工单《${topic.title}》"
            )
        }
    }

    fun deleteTopic(context: Context, topic: TopicItem) {
        val session = ensureValidSession(context)
        // 先尽量清理该 Topic 下自己上传的私有文件（别人上传的由数据库级联清理元数据）
        val files = runCatching { listFiles(context, topic.id) }.getOrDefault(emptyList())
        for (f in files) {
            if (f.authorUid == session.userId) {
                runCatching { deleteStorageObject(session, f.storagePath) }
            }
        }
        restDelete(session, "topics?id=eq.${topic.id}")
    }

    private fun touchTopicUpdatedAt(session: HubSession, topicId: String) {
        runCatching {
            restPatch(
                session,
                "topics?id=eq.$topicId",
                JSONObject().put("updated_at", isoNowUtc()).toString()
            )
        }
    }

    // ==================== 内置 Markdown 说明书 ====================

    fun listGuides(context: Context, topicId: String): List<TopicGuide> {
        val session = ensureValidSession(context)
        val raw = restGet(session, "topic_guides?select=*&topic_id=eq.$topicId&order=updated_at.desc")
        val arr = JSONArray(raw)
        val out = mutableListOf<TopicGuide>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                TopicGuide(
                    id = o.getString("id"),
                    topicId = o.getString("topic_id"),
                    title = o.getString("title"),
                    markdownContent = o.optString("markdown_content", ""),
                    author = o.optString("author", "zzy"),
                    authorUid = o.optString("author_uid", ""),
                    createdAt = o.optString("created_at", ""),
                    updatedAt = o.optString("updated_at", "")
                )
            )
        }
        return out
    }

    fun getGuide(context: Context, guideId: String): TopicGuide? {
        val session = ensureValidSession(context)
        val raw = restGet(session, "topic_guides?select=*&id=eq.$guideId")
        val arr = JSONArray(raw)
        if (arr.length() == 0) return null
        val o = arr.getJSONObject(0)
        return TopicGuide(
            id = o.getString("id"),
            topicId = o.getString("topic_id"),
            title = o.getString("title"),
            markdownContent = o.optString("markdown_content", ""),
            author = o.optString("author", "zzy"),
            authorUid = o.optString("author_uid", ""),
            createdAt = o.optString("created_at", ""),
            updatedAt = o.optString("updated_at", "")
        )
    }

    fun createGuide(
        context: Context,
        topicId: String,
        topicTitle: String,
        title: String,
        markdownContent: String
    ): TopicGuide {
        val session = ensureValidSession(context)
        val body = JSONObject()
            .put("topic_id", topicId)
            .put("title", title.trim())
            .put("markdown_content", markdownContent)
            .put("author", session.memberKey)
            .put("author_uid", session.userId)
            .toString()

        val resp = restPost(session, "topic_guides", body)
        val o = JSONArray(resp).getJSONObject(0)
        val guide = TopicGuide(
            id = o.getString("id"),
            topicId = o.getString("topic_id"),
            title = o.getString("title"),
            markdownContent = o.optString("markdown_content", ""),
            author = o.optString("author", session.memberKey),
            authorUid = o.optString("author_uid", session.userId),
            createdAt = o.optString("created_at", ""),
            updatedAt = o.optString("updated_at", "")
        )
        touchTopicUpdatedAt(session, topicId)
        pushNotificationToOther(
            session = session,
            topicId = topicId,
            guideId = guide.id,
            actionType = "ADD_MD",
            summary = "${session.displayName} 在《$topicTitle》发布了说明书：${guide.title}"
        )
        return guide
    }

    fun updateGuide(
        context: Context,
        guide: TopicGuide,
        topicTitle: String,
        newTitle: String,
        newMarkdown: String
    ) {
        val session = ensureValidSession(context)
        val patch = JSONObject()
            .put("title", newTitle.trim())
            .put("markdown_content", newMarkdown)
            .put("updated_at", isoNowUtc())
            .toString()
        restPatch(session, "topic_guides?id=eq.${guide.id}", patch)
        touchTopicUpdatedAt(session, guide.topicId)
        pushNotificationToOther(
            session = session,
            topicId = guide.topicId,
            guideId = guide.id,
            actionType = "ADD_MD",
            summary = "${session.displayName} 更新了《$topicTitle》里的说明书：${newTitle.trim()}"
        )
    }

    fun deleteGuide(context: Context, guide: TopicGuide) {
        val session = ensureValidSession(context)
        restDelete(session, "topic_guides?id=eq.${guide.id}")
    }

    // ==================== 50MB 私有文件上传、流式下载与删除 ====================

    fun listFiles(context: Context, topicId: String): List<TopicFile> {
        val session = ensureValidSession(context)
        val raw = restGet(session, "topic_files?select=*&topic_id=eq.$topicId&order=created_at.desc")
        val arr = JSONArray(raw)
        val out = mutableListOf<TopicFile>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                TopicFile(
                    id = o.getString("id"),
                    topicId = o.getString("topic_id"),
                    fileName = o.getString("file_name"),
                    fileSize = o.optLong("file_size", 0L),
                    mimeType = o.optString("mime_type", "application/octet-stream"),
                    purposeNote = o.optString("purpose_note", ""),
                    storagePath = o.getString("storage_path"),
                    uploadedBy = o.optString("uploaded_by", "zzy"),
                    authorUid = o.optString("author_uid", ""),
                    createdAt = o.optString("created_at", "")
                )
            )
        }
        return out
    }

    fun uploadFile(
        context: Context,
        topicId: String,
        topicTitle: String,
        uri: Uri,
        fileName: String,
        fileSize: Long,
        mimeType: String,
        purposeNote: String,
        onProgress: (Int) -> Unit
    ): TopicFile {
        if (fileSize > MAX_UPLOAD_BYTES) {
            throw IllegalArgumentException("单个文件不能超过 200MB 哦（当前 ${formatFileSize(fileSize)}）")
        }
        val session = ensureValidSession(context)
        val safeExt = fileName.substringAfterLast('.', "").lowercase()
            .replace(Regex("[^a-z0-9]"), "").take(10)
        val baseId = UUID.randomUUID().toString()
        val finalStoragePath: String

        if (fileSize <= SINGLE_PART_LIMIT_BYTES) {
            val objectKey = "files/$topicId/$baseId${if (safeExt.isNotEmpty()) ".$safeExt" else ""}"
            uploadStreamToStorage(
                session = session,
                objectKey = objectKey,
                contentType = mimeType.ifBlank { "application/octet-stream" },
                expectedLength = fileSize,
                openStream = {
                    context.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("无法读取选中的文件")
                },
                onProgress = onProgress
            )
            finalStoragePath = objectKey
        } else {
            // >42MB 大文件自动拆分为 40MB 分片上传（突破云端单文件 50MB 上限，下载端透明无感拼接还原）
            val chunkKeys = JSONArray()
            var uploadedBytes = 0L
            var partIndex = 0
            val tmpChunk = File(context.cacheDir, "hub_chunk_$baseId.tmp")
            try {
                (context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("无法读取选中的文件")).use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        var partBytes = 0L
                        FileOutputStream(tmpChunk).use { out ->
                            while (partBytes < CHUNK_SIZE_BYTES) {
                                val toRead = minOf(buf.size.toLong(), CHUNK_SIZE_BYTES - partBytes).toInt()
                                val n = input.read(buf, 0, toRead)
                                if (n == -1) break
                                out.write(buf, 0, n)
                                partBytes += n
                            }
                            out.flush()
                        }
                        if (partBytes <= 0L) break
                        val partKey = "files/$topicId/$baseId.part$partIndex"
                        val baseUploaded = uploadedBytes
                        uploadStreamToStorage(
                            session = session,
                            objectKey = partKey,
                            contentType = "application/octet-stream",
                            expectedLength = partBytes,
                            openStream = { tmpChunk.inputStream() },
                            onProgress = { partPct ->
                                val approx = baseUploaded + (partBytes * partPct / 100L)
                                val totalPct = ((approx * 100L) / fileSize.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
                                onProgress(totalPct)
                            }
                        )
                        chunkKeys.put(partKey)
                        uploadedBytes += partBytes
                        partIndex++
                    }
                }
            } finally {
                runCatching { tmpChunk.delete() }
            }
            val manifestKey = "files/$topicId/$baseId.manifest.json"
            val manifestJson = JSONObject()
                .put("chunks", chunkKeys)
                .put("totalSize", uploadedBytes)
                .put("fileName", fileName)
                .toString()
            uploadBytesToStorage(
                session = session,
                objectKey = manifestKey,
                contentType = "application/json",
                bytes = manifestJson.toByteArray(Charsets.UTF_8)
            )
            onProgress(100)
            finalStoragePath = "$CHUNKED_PREFIX$manifestKey"
        }

        val metaBody = JSONObject()
            .put("topic_id", topicId)
            .put("file_name", fileName)
            .put("file_size", fileSize)
            .put("mime_type", mimeType.ifBlank { "application/octet-stream" })
            .put("purpose_note", purposeNote.trim())
            .put("storage_path", finalStoragePath)
            .put("uploaded_by", session.memberKey)
            .put("author_uid", session.userId)
            .toString()

        val resp = restPost(session, "topic_files", metaBody)
        val o = JSONArray(resp).getJSONObject(0)
        val tf = TopicFile(
            id = o.getString("id"),
            topicId = o.getString("topic_id"),
            fileName = o.getString("file_name"),
            fileSize = o.optLong("file_size", fileSize),
            mimeType = o.optString("mime_type", mimeType),
            purposeNote = o.optString("purpose_note", ""),
            storagePath = o.getString("storage_path"),
            uploadedBy = o.optString("uploaded_by", session.memberKey),
            authorUid = o.optString("author_uid", session.userId),
            createdAt = o.optString("created_at", "")
        )
        touchTopicUpdatedAt(session, topicId)
        val noteHint = if (purposeNote.isNotBlank()) "（${purposeNote.trim().take(24)}）" else ""
        pushNotificationToOther(
            session = session,
            topicId = topicId,
            guideId = null,
            actionType = "UPLOAD_FILE",
            summary = "${session.displayName} 在《$topicTitle》上传了文件：${fileName}$noteHint"
        )
        return tf
    }

    fun downloadFileToLocal(
        context: Context,
        topicFile: TopicFile,
        onProgress: (Int) -> Unit
    ): File {
        val session = ensureValidSession(context)
        val dir = File(context.filesDir, "hub_downloads/${topicFile.topicId}").apply { mkdirs() }
        val safeName = topicFile.fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val dest = File(dir, safeName)
        val temp = File(dir, "$safeName.part")

        try {
            if (topicFile.storagePath.startsWith(CHUNKED_PREFIX)) {
                val manifestKey = topicFile.storagePath.removePrefix(CHUNKED_PREFIX)
                val manifestText = downloadStorageBytes(session, manifestKey).toString(Charsets.UTF_8)
                val manifest = JSONObject(manifestText)
                val chunks = manifest.getJSONArray("chunks")
                val total = manifest.optLong("totalSize", topicFile.fileSize).coerceAtLeast(1L)
                var readTotal = 0L
                var lastPct = -1

                FileOutputStream(temp).use { output ->
                    for (i in 0 until chunks.length()) {
                        val partKey = chunks.getString(i)
                        val url = URL("$SUPABASE_URL/storage/v1/object/authenticated/$STORAGE_BUCKET/${encodeStoragePath(partKey)}")
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 15000
                            readTimeout = 90000
                            setRequestProperty("apikey", PUBLISHABLE_KEY)
                            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
                        }
                        try {
                            val code = conn.responseCode
                            if (code !in 200..299) {
                                throw RuntimeException("分片 ${i + 1} 下载失败 (HTTP $code)")
                            }
                            BufferedInputStream(conn.inputStream).use { input ->
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n == -1) break
                                    output.write(buf, 0, n)
                                    readTotal += n
                                    val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        } finally {
                            runCatching { conn.disconnect() }
                        }
                    }
                    output.flush()
                }
            } else {
                val url = URL("$SUPABASE_URL/storage/v1/object/authenticated/$STORAGE_BUCKET/${encodeStoragePath(topicFile.storagePath)}")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 60000
                    setRequestProperty("apikey", PUBLISHABLE_KEY)
                    setRequestProperty("Authorization", "Bearer ${session.accessToken}")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw RuntimeException("下载失败 (HTTP $code)")
                    }
                    val total = conn.contentLengthLong.let { if (it > 0) it else topicFile.fileSize }
                    BufferedInputStream(conn.inputStream).use { input ->
                        FileOutputStream(temp).use { output ->
                            val buf = ByteArray(16 * 1024)
                            var readTotal = 0L
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n == -1) break
                                output.write(buf, 0, n)
                                readTotal += n
                                if (total > 0) {
                                    val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                } finally {
                    runCatching { conn.disconnect() }
                }
            }
            if (dest.exists()) dest.delete()
            temp.renameTo(dest)
            onProgress(100)
            return dest
        } finally {
            runCatching { temp.delete() }
        }
    }

    fun getDownloadedLocalFileIfExists(context: Context, topicFile: TopicFile): File? {
        val dir = File(context.filesDir, "hub_downloads/${topicFile.topicId}")
        val safeName = topicFile.fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val f = File(dir, safeName)
        return if (f.exists() && f.length() > 0L) f else null
    }

    fun deleteFile(context: Context, topicFile: TopicFile) {
        val session = ensureValidSession(context)
        if (topicFile.storagePath.startsWith(CHUNKED_PREFIX)) {
            val manifestKey = topicFile.storagePath.removePrefix(CHUNKED_PREFIX)
            runCatching {
                val manifest = JSONObject(downloadStorageBytes(session, manifestKey).toString(Charsets.UTF_8))
                val chunks = manifest.getJSONArray("chunks")
                for (i in 0 until chunks.length()) {
                    runCatching { deleteStorageObject(session, chunks.getString(i)) }
                }
            }
            runCatching { deleteStorageObject(session, manifestKey) }
        } else {
            runCatching { deleteStorageObject(session, topicFile.storagePath) }
        }
        restDelete(session, "topic_files?id=eq.${topicFile.id}")
        getDownloadedLocalFileIfExists(context, topicFile)?.delete()
    }

    private fun downloadStorageBytes(session: HubSession, objectKey: String): ByteArray {
        val url = URL("$SUPABASE_URL/storage/v1/object/authenticated/$STORAGE_BUCKET/${encodeStoragePath(objectKey)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) throw RuntimeException("读取云端清单失败 (HTTP $code)")
            conn.inputStream.use { it.readBytes() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    // ==================== 评论、提需求与 1~4 张问题截图 ====================

    fun listComments(context: Context, topicId: String): List<TopicComment> {
        val session = ensureValidSession(context)
        val raw = restGet(session, "topic_comments?select=*&topic_id=eq.$topicId&order=created_at.asc")
        val arr = JSONArray(raw)
        val out = mutableListOf<TopicComment>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val imgs = mutableListOf<String>()
            val imgArr = o.optJSONArray("image_paths")
            if (imgArr != null) {
                for (j in 0 until imgArr.length()) {
                    val p = imgArr.optString(j)
                    if (p.isNotBlank()) imgs.add(p)
                }
            }
            out.add(
                TopicComment(
                    id = o.getString("id"),
                    topicId = o.getString("topic_id"),
                    author = o.optString("author", "zzy"),
                    authorUid = o.optString("author_uid", ""),
                    kind = o.optString("kind", TopicComment.KIND_COMMENT),
                    content = o.optString("content", ""),
                    imagePaths = imgs,
                    isResolved = o.optBoolean("is_resolved", false),
                    createdAt = o.optString("created_at", "")
                )
            )
        }
        return out
    }

    fun postCommentWithScreenshots(
        context: Context,
        topicId: String,
        topicTitle: String,
        kind: String,
        content: String,
        screenshotUris: List<Uri>
    ): TopicComment {
        val session = ensureValidSession(context)
        val uploadedPaths = mutableListOf<String>()

        // 轻压缩每张截图到 <= 1600px JPEG（清晰保留报错文字同时极速秒传）
        for (uri in screenshotUris.take(4)) {
            val bytes = compressScreenshotToJpeg(context, uri)
            val objKey = "screenshots/$topicId/${UUID.randomUUID()}.jpg"
            uploadBytesToStorage(session, objKey, "image/jpeg", bytes)
            uploadedPaths.add(objKey)
        }

        val finalKind = if (uploadedPaths.isNotEmpty() && kind == TopicComment.KIND_COMMENT) {
            TopicComment.KIND_ISSUE_SCREENSHOT
        } else {
            kind
        }

        val pathsJson = JSONArray()
        uploadedPaths.forEach { pathsJson.put(it) }

        val body = JSONObject()
            .put("topic_id", topicId)
            .put("author", session.memberKey)
            .put("author_uid", session.userId)
            .put("kind", finalKind)
            .put("content", content.trim())
            .put("image_paths", pathsJson)
            .put("is_resolved", false)
            .toString()

        val resp = restPost(session, "topic_comments", body)
        val o = JSONArray(resp).getJSONObject(0)
        val comment = TopicComment(
            id = o.getString("id"),
            topicId = o.getString("topic_id"),
            author = o.optString("author", session.memberKey),
            authorUid = o.optString("author_uid", session.userId),
            kind = o.optString("kind", finalKind),
            content = o.optString("content", ""),
            imagePaths = uploadedPaths,
            isResolved = false,
            createdAt = o.optString("created_at", "")
        )
        touchTopicUpdatedAt(session, topicId)

        val preview = content.trim().take(28).ifBlank {
            if (uploadedPaths.isNotEmpty()) "${uploadedPaths.size}张问题截图" else ""
        }
        val (actType, notifText) = when (finalKind) {
            TopicComment.KIND_ISSUE_SCREENSHOT -> "ISSUE_SCREENSHOT" to
                "${session.displayName} 在《$topicTitle》发了问题截图：$preview"
            TopicComment.KIND_REQUEST -> "NEW_REQUEST" to
                "${session.displayName} 在《$topicTitle》提了新需求：$preview"
            else -> "NEW_COMMENT" to
                "${session.displayName} 在《$topicTitle》评论了：$preview"
        }
        pushNotificationToOther(session, topicId, null, actType, notifText)
        return comment
    }

    fun toggleCommentResolved(
        context: Context,
        comment: TopicComment,
        topicTitle: String,
        newResolved: Boolean
    ) {
        val session = ensureValidSession(context)
        restPatch(
            session,
            "topic_comments?id=eq.${comment.id}",
            JSONObject().put("is_resolved", newResolved).toString()
        )
        if (newResolved) {
            val label = if (comment.kind == TopicComment.KIND_ISSUE_SCREENSHOT) "问题截图" else "需求"
            pushNotificationToOther(
                session = session,
                topicId = comment.topicId,
                guideId = null,
                actionType = "DONE_REQUEST",
                summary = "${session.displayName} 已将《$topicTitle》中的${label}标为“已搞定” ✅"
            )
        }
    }

    fun deleteComment(context: Context, comment: TopicComment) {
        val session = ensureValidSession(context)
        for (path in comment.imagePaths) {
            runCatching { deleteStorageObject(session, path) }
        }
        restDelete(session, "topic_comments?id=eq.${comment.id}")
    }

    fun loadPrivateImageBitmap(context: Context, storagePath: String): Bitmap? {
        imageCache.get(storagePath)?.let { return it }
        val session = ensureValidSession(context)
        val url = URL("$SUPABASE_URL/storage/v1/object/authenticated/$STORAGE_BUCKET/${encodeStoragePath(storagePath)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 20000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            imageCache.put(storagePath, bmp)
            bmp
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    // ==================== 🔔 小铃铛未读动态提醒 ====================

    fun listNotifications(context: Context, unreadOnly: Boolean = false): List<TopicNotification> {
        val session = ensureValidSession(context)
        val filter = if (unreadOnly) "&is_read=eq.false" else ""
        val raw = restGet(
            session,
            "topic_notifications?select=*&recipient=eq.${session.memberKey}$filter&order=created_at.desc&limit=50"
        )
        val arr = JSONArray(raw)
        val out = mutableListOf<TopicNotification>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                TopicNotification(
                    id = o.getString("id"),
                    recipient = o.getString("recipient"),
                    actor = o.getString("actor"),
                    actorUid = o.getString("actor_uid"),
                    topicId = o.optString("topic_id", "").takeIf { it.isNotBlank() && it != "null" },
                    guideId = o.optString("guide_id", "").takeIf { it.isNotBlank() && it != "null" },
                    actionType = o.optString("action_type", ""),
                    summary = o.optString("summary", ""),
                    isRead = o.optBoolean("is_read", false),
                    createdAt = o.optString("created_at", "")
                )
            )
        }
        return out
    }

    fun getUnreadCount(context: Context): Int {
        return try {
            listNotifications(context, unreadOnly = true).size
        } catch (_: Throwable) {
            0
        }
    }

    fun markNotificationRead(context: Context, notifId: String) {
        val session = ensureValidSession(context)
        restPatch(
            session,
            "topic_notifications?id=eq.$notifId",
            JSONObject().put("is_read", true).toString()
        )
    }

    fun markTopicNotificationsRead(context: Context, topicId: String) {
        val session = ensureValidSession(context)
        runCatching {
            restPatch(
                session,
                "topic_notifications?recipient=eq.${session.memberKey}&topic_id=eq.$topicId&is_read=eq.false",
                JSONObject().put("is_read", true).toString()
            )
        }
    }

    fun markAllNotificationsRead(context: Context) {
        val session = ensureValidSession(context)
        restPatch(
            session,
            "topic_notifications?recipient=eq.${session.memberKey}&is_read=eq.false",
            JSONObject().put("is_read", true).toString()
        )
    }

    private fun pushNotificationToOther(
        session: HubSession,
        topicId: String?,
        guideId: String?,
        actionType: String,
        summary: String
    ) {
        runCatching {
            val body = JSONObject()
                .put("recipient", session.otherMemberKey)
                .put("actor", session.memberKey)
                .put("actor_uid", session.userId)
                .put("action_type", actionType)
                .put("summary", summary)
                .put("is_read", false)
            if (topicId != null) body.put("topic_id", topicId)
            if (guideId != null) body.put("guide_id", guideId)
            restPost(session, "topic_notifications", body.toString())
        }
    }

    // ==================== 底层 HTTP & 工具方法 ====================

    private fun compressScreenshotToJpeg(context: Context, uri: Uri): ByteArray {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, boundsOpts)
        }
        val maxSide = maxOf(boundsOpts.outWidth, boundsOpts.outHeight).coerceAtLeast(1)
        var sample = 1
        while (maxSide / sample > 1600) sample *= 2

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: throw IllegalStateException("无法解码选中的截图")

        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun uploadBytesToStorage(
        session: HubSession,
        objectKey: String,
        contentType: String,
        bytes: ByteArray
    ) {
        val url = URL("$SUPABASE_URL/storage/v1/object/$STORAGE_BUCKET/${encodeStoragePath(objectKey)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15000
            readTimeout = 30000
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("x-upsert", "true")
        }
        try {
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrDefault("")
                throw RuntimeException("截图上传失败 ($code): $err")
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun uploadStreamToStorage(
        session: HubSession,
        objectKey: String,
        contentType: String,
        expectedLength: Long,
        openStream: () -> java.io.InputStream,
        onProgress: (Int) -> Unit
    ) {
        val url = URL("$SUPABASE_URL/storage/v1/object/$STORAGE_BUCKET/${encodeStoragePath(objectKey)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15000
            readTimeout = 120000
            if (expectedLength > 0) {
                setFixedLengthStreamingMode(expectedLength)
            } else {
                setChunkedStreamingMode(32 * 1024)
            }
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            setRequestProperty("Content-Type", contentType)
            setRequestProperty("x-upsert", "true")
        }
        try {
            openStream().use { input ->
                conn.outputStream.use { output ->
                    val buf = ByteArray(16 * 1024)
                    var sent = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        sent += n
                        if (expectedLength > 0) {
                            val pct = ((sent * 100L) / expectedLength).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText() }.getOrDefault("")
                throw RuntimeException("文件上传失败 ($code): $err")
            }
            onProgress(100)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun deleteStorageObject(session: HubSession, objectKey: String) {
        val url = URL("$SUPABASE_URL/storage/v1/object/$STORAGE_BUCKET/${encodeStoragePath(objectKey)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"
            connectTimeout = 10000
            readTimeout = 15000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            setRequestProperty("Authorization", "Bearer ${session.accessToken}")
        }
        try {
            conn.responseCode
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun restGet(session: HubSession, pathWithQuery: String): String {
        val (code, body) = rawRequest(
            method = "GET",
            urlStr = "$SUPABASE_URL/rest/v1/$pathWithQuery",
            bearer = session.accessToken,
            jsonBody = null
        )
        if (code !in 200..299) throw RuntimeException("读取数据失败 ($code): ${body.take(160)}")
        return body
    }

    private fun restPost(session: HubSession, path: String, jsonBody: String): String {
        val (code, body) = rawRequest(
            method = "POST",
            urlStr = "$SUPABASE_URL/rest/v1/$path",
            bearer = session.accessToken,
            jsonBody = jsonBody,
            preferHeader = "return=representation"
        )
        if (code !in 200..299) throw RuntimeException("提交失败 ($code): ${body.take(160)}")
        return body
    }

    private fun restPatch(session: HubSession, pathWithQuery: String, jsonBody: String): String {
        val (code, body) = rawRequest(
            method = "PATCH",
            urlStr = "$SUPABASE_URL/rest/v1/$pathWithQuery",
            bearer = session.accessToken,
            jsonBody = jsonBody,
            preferHeader = "return=minimal"
        )
        if (code !in 200..299) throw RuntimeException("更新失败 ($code): ${body.take(160)}")
        return body
    }

    private fun restDelete(session: HubSession, pathWithQuery: String) {
        val (code, body) = rawRequest(
            method = "DELETE",
            urlStr = "$SUPABASE_URL/rest/v1/$pathWithQuery",
            bearer = session.accessToken,
            jsonBody = null
        )
        if (code !in 200..299) throw RuntimeException("删除失败 ($code): ${body.take(160)}")
    }

    private fun rawRequest(
        method: String,
        urlStr: String,
        bearer: String?,
        jsonBody: String?,
        preferHeader: String? = null
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12000
            readTimeout = 20000
            setRequestProperty("apikey", PUBLISHABLE_KEY)
            if (bearer != null) {
                setRequestProperty("Authorization", "Bearer $bearer")
            }
            if (preferHeader != null) {
                setRequestProperty("Prefer", preferHeader)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        return try {
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun encodeStoragePath(path: String): String {
        return path.split('/').joinToString("/") { seg ->
            URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
    }

    private fun isoNowUtc(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(java.util.Date())
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024L -> "${bytes} B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
        }
    }

    fun formatFriendlyTime(isoStr: String): String {
        if (isoStr.isBlank()) return ""
        return try {
            val clean = isoStr.substringBefore('.').replace("Z", "")
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = parser.parse(clean) ?: return isoStr.take(16)
            val diffSec = (System.currentTimeMillis() - date.time) / 1000L
            when {
                diffSec < 60 -> "刚刚"
                diffSec < 3600 -> "${diffSec / 60}分钟前"
                diffSec < 86400 -> "${diffSec / 3600}小时前"
                else -> SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(date)
            }
        } catch (_: Throwable) {
            isoStr.take(16).replace('T', ' ')
        }
    }
}
