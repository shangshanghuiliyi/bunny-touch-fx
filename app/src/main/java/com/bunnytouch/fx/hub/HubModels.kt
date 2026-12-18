package com.bunnytouch.fx.hub

/**
 * 双人专属空间登录会话（持久化保存，首次输入暗号后永久自动续期免密进入）
 */
data class HubSession(
    val memberKey: String,     // "zzy" | "bingnan"
    val displayName: String,   // "zzy" | "冰南南南南"
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAtSec: Long
) {
    val otherMemberKey: String
        get() = if (memberKey == MEMBER_ZZY) MEMBER_BINGNAN else MEMBER_ZZY

    companion object {
        const val MEMBER_ZZY = "zzy"
        const val MEMBER_BINGNAN = "bingnan"

        fun displayNameOf(memberKey: String): String =
            if (memberKey == MEMBER_BINGNAN) "冰南南南南" else "zzy"
    }
}

data class TopicItem(
    val id: String,
    val title: String,
    val description: String,
    val status: String,        // "active" | "archived"
    val isPinned: Boolean,
    val createdBy: String,     // "zzy" | "bingnan"
    val authorUid: String,
    val createdAt: String,
    val updatedAt: String,
    val guideCount: Int = 0,
    val fileCount: Int = 0,
    val commentCount: Int = 0,
    val hasUnread: Boolean = false,
    val searchableExtras: String = ""
) {
    val isArchived: Boolean get() = status == "archived"
}

data class TopicGuide(
    val id: String,
    val topicId: String,
    val title: String,
    val markdownContent: String,
    val author: String,
    val authorUid: String,
    val createdAt: String,
    val updatedAt: String
)

data class TopicFile(
    val id: String,
    val topicId: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val purposeNote: String,
    val storagePath: String,
    val uploadedBy: String,
    val authorUid: String,
    val createdAt: String
) {
    val isApk: Boolean
        get() = fileName.lowercase().endsWith(".apk") ||
            mimeType.equals("application/vnd.android.package-archive", ignoreCase = true)

    val isMarkdown: Boolean
        get() = fileName.lowercase().endsWith(".md") ||
            fileName.lowercase().endsWith(".markdown")

    val isImage: Boolean
        get() {
            val lower = fileName.lowercase()
            return mimeType.startsWith("image/") ||
                lower.endsWith(".png") || lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") || lower.endsWith(".webp") || lower.endsWith(".gif")
        }
}

data class TopicComment(
    val id: String,
    val topicId: String,
    val author: String,
    val authorUid: String,
    val kind: String,          // "comment" | "request" | "issue_screenshot"
    val content: String,
    val imagePaths: List<String>,
    val isResolved: Boolean,
    val createdAt: String
) {
    companion object {
        const val KIND_COMMENT = "comment"
        const val KIND_REQUEST = "request"
        const val KIND_ISSUE_SCREENSHOT = "issue_screenshot"
    }
}

data class TopicNotification(
    val id: String,
    val recipient: String,
    val actor: String,
    val actorUid: String,
    val topicId: String?,
    val guideId: String?,
    val actionType: String,
    val summary: String,
    val isRead: Boolean,
    val createdAt: String
)
