package com.wangzan101.mika.chat.ui

import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.workspace.SandboxPaths
import com.wangzan101.mika.ui.MarkdownModel

/**
 * 把回复里抽出的文件候选([MarkdownModel.workspaceRefs]:Markdown 链接、正文裸写的路径、裸文件名)
 * 转成附件渲染模型(照片/视频/文件分好,大小留空);越界(`..`)和不在 `/workspace/` 下的引用丢弃。
 * 这只是候选:画卡片前还要经 [AttachFiles.resolveOutputRefs] 核实文件真的在对话工作区里,不存在的不画(没有幽灵卡片)。
 */
fun outputRefsParsed(answer: String): AttachmentMessage.Parsed {
    val items = MarkdownModel.workspaceRefs(answer)
        .mapNotNull { SandboxPaths.normalize(it) }
        .filter { it.startsWith(SandboxPaths.WORKSPACE + "/") }
        .distinct()
        .map { AttachmentMessage.Item(it, size = "") }
    return AttachmentMessage.Parsed(
        photos = items.filter { it.photo },
        files = items.filterNot { it.photo || it.video },
        words = "",
        videos = items.filter { it.video },
    )
}

/**
 * 核实候选真的在工作区里,核实到的换上真实路径和大小,核实不到的丢弃。
 * [stat] 给相对工作区的路径(如 `out/conversa.pdf`),文件在就返回字节数,不在为 null;
 * 候选的原路径不在时按文件名在 [index](文件名 → 相对路径,见 [workspaceFileIndex])里找——
 * 裸文件名(`conversa.pdf`)和写错层级的路径都靠这一步落到真文件上。同一真文件只留一张卡。
 */
fun verifiedOutputRefs(
    candidates: AttachmentMessage.Parsed,
    stat: (String) -> Long?,
    index: () -> Map<String, String>,
): AttachmentMessage.Parsed {
    var byName: Map<String, String>? = null
    val seen = mutableSetOf<String>()
    fun resolve(item: AttachmentMessage.Item): AttachmentMessage.Item? {
        val rel = item.path.removePrefix(SandboxPaths.WORKSPACE + "/")
        val exact = stat(rel)
        val found = if (exact != null) rel to exact else {
            val map = byName ?: index().also { byName = it }
            val hit = map[item.name] ?: return null
            hit to (stat(hit) ?: return null)
        }
        if (!seen.add(found.first)) return null
        return AttachmentMessage.Item(
            SandboxPaths.WORKSPACE + "/" + found.first,
            AttachmentLines.sizeLabel(found.second),
        )
    }
    return AttachmentMessage.Parsed(
        photos = candidates.photos.mapNotNull(::resolve),
        files = candidates.files.mapNotNull(::resolve),
        words = "",
        videos = candidates.videos.mapNotNull(::resolve),
    )
}

/**
 * 工作区里文件名 → 相对路径的索引,给裸文件名找真文件用。广度优先,浅的先赢,同层按名字排,结果稳定。
 * [listDir] 给相对路径返回里面名字;不是目录(文件、链接、读不到)返回 null。
 * 跳过隐藏项(点开头)、`inbox/`(用户上传的,不当交付物回显)和依赖目录;最多看 [maxEntries] 项、深 [maxDepth] 层,
 * 免得一个大工作区拖住每条回复的渲染。
 */
fun workspaceFileIndex(
    listDir: (String) -> List<String>?,
    maxEntries: Int = 4_000,
    maxDepth: Int = 6,
): Map<String, String> {
    val index = LinkedHashMap<String, String>()
    var seen = 0
    // (相对路径, 深度, 里面名字):探目录时读到的名字带着走,不重复读
    val queue = ArrayDeque<Triple<String, Int, List<String>>>()
    queue.add(Triple("", 0, listDir("")?.sorted().orEmpty()))
    while (queue.isNotEmpty() && seen < maxEntries) {
        val (dir, depth, names) = queue.removeFirst()
        for (name in names) {
            if (++seen > maxEntries) break
            if (name.startsWith(".") || name in SKIP_DIRS) continue
            if (dir.isEmpty() && name == "inbox") continue
            val rel = if (dir.isEmpty()) name else "$dir/$name"
            val children = if (depth < maxDepth) listDir(rel)?.sorted() else null
            if (children != null) queue.add(Triple(rel, depth + 1, children))
            else index.putIfAbsent(name, rel)
        }
    }
    return index
}

private val SKIP_DIRS = setOf("node_modules", "__pycache__", "venv", ".venv")
