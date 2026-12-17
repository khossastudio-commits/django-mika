package com.wangzan101.mika.chat.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceRefTest {
    @Test
    fun outputRefsParsedSplitsPhotosAndFiles() {
        val p = outputRefsParsed("看图 ![图](/workspace/a.png) 和 [报告](/workspace/b.csv)")
        assertEquals(listOf("/workspace/a.png"), p.photos.map { it.path })
        assertEquals(listOf("/workspace/b.csv"), p.files.map { it.path })
    }

    @Test
    fun outputRefsParsedDropsEscape() {
        val p = outputRefsParsed("![x](/workspace/../x) ![y](/workspace/a.png)")
        assertEquals(listOf("/workspace/a.png"), p.photos.map { it.path })
    }

    @Test
    fun outputRefsParsedDecodesPercentEscapes() {
        val p = outputRefsParsed("[a](/workspace/my%20report.csv) ![图](/workspace/%E6%8A%A5%E5%91%8A.png)")
        assertEquals(listOf("/workspace/报告.png"), p.photos.map { it.path })
        assertEquals(listOf("/workspace/my report.csv"), p.files.map { it.path })
    }

    @Test
    fun outputRefsParsedDropsEncodedEscape() {
        val p = outputRefsParsed("[x](/workspace/%2E%2E/x) ![y](/workspace/a.png)")
        assertEquals(listOf("/workspace/a.png"), p.photos.map { it.path })
        assertEquals(emptyList<String>(), p.files.map { it.path })
    }

    @Test
    fun outputRefsParsedSplitsVideosOutOfFiles() {
        val p = outputRefsParsed("Vídeo em /workspace/out/clip.mp4 e relatório conversa.pdf")
        assertEquals(listOf("/workspace/out/clip.mp4"), p.videos.map { it.path })
        assertEquals(listOf("/workspace/conversa.pdf"), p.files.map { it.path })
    }

    // 核实:原路径在的留下来并带上大小;裸文件名按索引找到真文件;不存在的不画(没有幽灵卡片)
    @Test
    fun verifiedOutputRefsKeepsOnlyExisting() {
        val candidates = outputRefsParsed("conversa.pdf, /workspace/out/clip.mp4 e fantasma.pdf")
        val sizes = mapOf("docs/conversa.pdf" to 2048L, "out/clip.mp4" to 5_000_000L)
        val verified = verifiedOutputRefs(candidates, stat = { sizes[it] }) {
            mapOf("conversa.pdf" to "docs/conversa.pdf")
        }
        assertEquals(listOf("/workspace/docs/conversa.pdf"), verified.files.map { it.path })
        assertEquals(listOf("2 KB"), verified.files.map { it.size })
        assertEquals(listOf("/workspace/out/clip.mp4"), verified.videos.map { it.path })
    }

    // 同一真文件被提两次(裸名+完整路径)只留一张卡
    @Test
    fun verifiedOutputRefsDeduplicatesSameFile() {
        val candidates = AttachmentMessage.Parsed(
            photos = emptyList(),
            files = listOf(
                AttachmentMessage.Item("/workspace/conversa.pdf", ""),
                AttachmentMessage.Item("/workspace/docs/conversa.pdf", ""),
            ),
            words = "",
        )
        val verified = verifiedOutputRefs(candidates, stat = { rel -> if (rel == "docs/conversa.pdf") 10L else null }) {
            mapOf("conversa.pdf" to "docs/conversa.pdf")
        }
        assertEquals(listOf("/workspace/docs/conversa.pdf"), verified.files.map { it.path })
    }

    // 索引:浅的先赢,跳过 inbox、隐藏目录和依赖目录
    @Test
    fun workspaceFileIndexFindsByName() {
        val tree = mapOf<String, List<String>?>(
            "" to listOf("inbox", ".git", "node_modules", "docs", "conversa.pdf"),
            "inbox" to listOf("upload.pdf"),
            "docs" to listOf("conversa.pdf", "notas.txt"),
            "conversa.pdf" to null, "docs/conversa.pdf" to null, "docs/notas.txt" to null,
        )
        val index = workspaceFileIndex { tree[it] }
        assertEquals("conversa.pdf", index["conversa.pdf"])
        assertEquals("docs/notas.txt", index["notas.txt"])
        assertEquals(null, index["upload.pdf"])
    }
}
