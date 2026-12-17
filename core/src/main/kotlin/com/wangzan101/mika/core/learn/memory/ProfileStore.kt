package com.wangzan101.mika.core.learn.memory

import kotlinx.serialization.Serializable

@Serializable
enum class ProfileStatus { active, superseded }

@Serializable
data class ProfileEntry(val id: String, val text: String, val atMs: Long, val status: ProfileStatus,
    val supersededAtMs: Long? = null)

interface ProfileBackend {
    fun read(): List<ProfileEntry>
    fun write(entries: List<ProfileEntry>)
}

sealed interface ProfileChange {
    data class Applied(val entry: ProfileEntry?) : ProfileChange
    data class Rejected(val code: String, val existing: List<ProfileEntry>) : ProfileChange
}

/**
 * 小型独立画像(称呼、名字、所在地、语言这类每轮都要带上的稳定偏好);模型改动按唯一片段定位,
 * 用户在「记忆」页改动按 id 定位。每次写入后读回核对:读回对不上就报 `write_failed`,不假装存好了。
 * 写入只影响下一次 Run 的快照(前台背景每轮现读,下一句就生效)。
 */
class ProfileStore(private val backend: ProfileBackend, private val clock: () -> Long = System::currentTimeMillis,
    private val ids: () -> String, private val capacity: Int = 20) {
    @Synchronized fun snapshot(): List<ProfileEntry> = backend.read().filter { it.status == ProfileStatus.active }.map { it.copy() }

    @Synchronized fun add(text: String): ProfileChange {
        val all = backend.read()
        val active = all.filter { it.status == ProfileStatus.active }
        val clean = text.trim()
        if (!valid(clean)) return ProfileChange.Rejected("invalid_sentence", active)
        // 已经记着一模一样的:算已存好,不重复记
        active.firstOrNull { it.text == clean }?.let { return ProfileChange.Applied(it) }
        if (active.size >= capacity) return ProfileChange.Rejected("profile_full", active)
        val entry = ProfileEntry(ids(), clean, clock(), ProfileStatus.active)
        return writeVerified(all + entry, entry, active)
    }

    @Synchronized fun replace(segment: String, replacement: String): ProfileChange {
        val all = backend.read()
        val active = all.filter { it.status == ProfileStatus.active }
        val match = unique(active, segment) ?: return ProfileChange.Rejected("match_not_unique", active)
        val clean = replacement.trim()
        val nextText = match.text.replace(segment, clean)
        if (!valid(nextText) || clean.isEmpty()) return ProfileChange.Rejected("invalid_sentence", active)
        return supersede(all, active, match, nextText)
    }

    @Synchronized fun delete(segment: String): ProfileChange {
        val all = backend.read()
        val active = all.filter { it.status == ProfileStatus.active }
        val match = unique(active, segment) ?: return ProfileChange.Rejected("match_not_unique", active)
        return supersede(all, active, match, null)
    }

    /** 「记忆」页里用户亲手改一条:整句替换,按 id 定位,不受片段是否唯一影响。 */
    @Synchronized fun editById(id: String, text: String): ProfileChange {
        val all = backend.read()
        val active = all.filter { it.status == ProfileStatus.active }
        val match = active.firstOrNull { it.id == id } ?: return ProfileChange.Rejected("not_found", active)
        val clean = text.trim()
        if (!valid(clean)) return ProfileChange.Rejected("invalid_sentence", active)
        if (clean == match.text) return ProfileChange.Applied(match)
        return supersede(all, active, match, clean)
    }

    /** 「记忆」页里用户亲手删一条。 */
    @Synchronized fun deleteById(id: String): ProfileChange {
        val all = backend.read()
        val active = all.filter { it.status == ProfileStatus.active }
        val match = active.firstOrNull { it.id == id } ?: return ProfileChange.Rejected("not_found", active)
        return supersede(all, active, match, null)
    }

    /** 「全部清除」:画像一并清空(连被替代的旧条目),读回确认。 */
    @Synchronized fun clearAll() {
        backend.write(emptyList())
        check(backend.read().isEmpty()) { "profile clear did not persist" }
    }

    private fun supersede(all: List<ProfileEntry>, active: List<ProfileEntry>, match: ProfileEntry, nextText: String?): ProfileChange {
        val now = clock()
        val next = nextText?.let { ProfileEntry(ids(), it, now, ProfileStatus.active) }
        val rows = all.map { if (it.id == match.id) it.copy(status = ProfileStatus.superseded, supersededAtMs = now) else it } +
            listOfNotNull(next)
        return writeVerified(rows, next, active)
    }

    /** 写完读回:新条目在、且是生效状态(删除时为 null,不查)才算存好;对不上报 `write_failed`。 */
    private fun writeVerified(rows: List<ProfileEntry>, entry: ProfileEntry?, before: List<ProfileEntry>): ProfileChange {
        backend.write(rows)
        val back = backend.read()
        val ok = entry == null || back.any { it.id == entry.id && it.text == entry.text && it.status == ProfileStatus.active }
        return if (ok) ProfileChange.Applied(entry) else ProfileChange.Rejected("write_failed", before)
    }

    private fun unique(active: List<ProfileEntry>, segment: String): ProfileEntry? =
        segment.takeIf { it.isNotBlank() }?.let { key -> active.singleOrNull { key in it.text } }
            ?.takeIf { row -> row.text.windowed(segment.length).count { it == segment } == 1 }

    private fun valid(text: String) = text.isNotBlank() && text.length <= MAX_TEXT && '\n' !in text && '\r' !in text &&
        sentenceEnds(text) <= 1

    /**
     * 句末标点数;缩略语的点不算句末——「Prefere ser tratado por Sr. Denzel.」是一句话,
     * 以前数出两个点被拒,称呼这类偏好正好存不进去。单个大写字母加点(首字母缩写)同理。
     */
    private fun sentenceEnds(text: String): Int {
        val stripped = ABBREVIATION.replace(text) { it.value.dropLast(1) }
        return stripped.count { it in "。！？.!?" }
    }

    companion object {
        /** 一条画像最长多少字(「记忆」页输入框的字数上限也用它)。 */
        const val MAX_TEXT = 160

        // Sr. Sra. Dr. Dra. Mr. Mrs. Ms. Prof. etc.;用 safeRegex,别让设备正则引擎的问题杀掉类初始化
        private val ABBREVIATION = safeRegex(
            "(?i)\\b(sr|sra|srta|dr|dra|mr|mrs|ms|prof|profa|eng|arq|av|etc|ex|vs|st|jr)\\.|\\b([A-ZÀ-ÖØ-Þ])\\.",
            "(?!)",
        )
    }
}

object ProfileContext {
    fun render(snapshot: List<ProfileEntry>): String? = snapshot.takeIf { it.isNotEmpty() }
        ?.joinToString("\n", "User profile (for reference only; what the user says in this turn takes precedence):\n") { "- ${it.text}" }
}
