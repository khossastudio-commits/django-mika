package com.wangzan101.mika.frontdesk

import com.wangzan101.mika.core.learn.memory.MemoryIndex
import com.wangzan101.mika.core.learn.memory.MemoryItem
import com.wangzan101.mika.core.learn.memory.ProfileEntry
import com.wangzan101.mika.core.model.takeWhole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** 放进前台上下文的相关记忆总共最多这么多字。 */
const val DESK_MEMORY_MAX_CHARS = 1_500

/** 每句话最多取这么多条相关记忆。 */
private const val DESK_MEMORY_ITEMS = 5

/** 查一次记忆最多等这么久;读记忆文件卡住时只少这一段,前台照常说话。 */
const val DESK_MEMORY_TIMEOUT_MS = 3_000L

/**
 * 前台每句用户原话的记忆背景,一条一行,总长不超过 [DESK_MEMORY_MAX_CHARS]:
 * - 用户画像([profile]:称呼、名字、所在地、语言这类稳定偏好)每轮都带——靠检索的话,
 *   一句不相干的话检索不到「怎么称呼他」,前台就又忘了。画像本来就小(上限 20 条短句)。
 * - 再按这句话检索相关记忆补在后面(和画像一模一样的跳过)。
 * 都没有、或超过 [timeoutMs] 还没读出来时为 null。只读本机记忆,不联网。
 */
class AppDeskMemory(
    private val items: () -> List<MemoryItem>,
    private val timeoutMs: Long = DESK_MEMORY_TIMEOUT_MS,
    private val profile: () -> List<ProfileEntry> = { emptyList() },
) {
    suspend fun recall(text: String): String? {
        return withTimeoutOrNull(timeoutMs) {
            runInterruptible(Dispatchers.IO) {
                val profileLines = runCatching { profile() }.getOrDefault(emptyList()).map { it.text }
                val found = MemoryIndex(items()).search(text, DESK_MEMORY_ITEMS).map { it.first.content }
                render(profileLines + found.filter { it !in profileLines })
            }
        }
    }

    private fun render(lines: List<String>): String? {
        val out = StringBuilder()
        for (content in lines) {
            val line = "- " + content
            val next = if (out.isEmpty()) line else "\n$line"
            if (out.length + next.length > DESK_MEMORY_MAX_CHARS) {
                // 第一条就超长时截短放进去,别的放不下就不放了。
                if (out.isEmpty()) out.append(line.takeWhole(DESK_MEMORY_MAX_CHARS))
                break
            }
            out.append(next)
        }
        return out.toString().ifBlank { null }
    }
}
