package com.wangzan101.mika.frontdesk

import com.wangzan101.mika.cap.sandbox.SharedFile
import com.wangzan101.mika.core.agent.AttachmentLines
import com.wangzan101.mika.core.agent.GeneratedAudio
import com.wangzan101.mika.core.agent.GeneratedPhoto
import com.wangzan101.mika.core.agent.GeneratedVideo
import com.wangzan101.mika.core.agent.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 外部入口(MCP)看到的对话附件:用户上传的也要在里面,不只 Mika 交出的。 */
class ExternalDeskItemsTest {

    @Test fun uploadsAreListedWithKindAndWorkspaces() {
        val userText = AttachmentLines.composeBytes(
            "Analisa isto",
            listOf("/workspace/inbox/conversa.pdf" to 2048L, "/workspace/inbox/clip.mp4" to 5000L, "/workspace/inbox/foto.jpg" to 100L),
        )
        val records = listOf(
            Turn(userText, "Pronto", "desk", deskTasks = listOf("child1")) to emptyList<SharedFile>(),
        )
        val refs = deskItemRefs("parent", records)
        assertEquals(listOf("conversa.pdf", "clip.mp4", "foto.jpg"), refs.map { it.item.name })
        assertEquals(listOf("file", "video", "image"), refs.map { it.item.kind })
        assertEquals(listOf("/workspace/inbox/conversa.pdf"), refs.take(1).map { it.path })
        // 上传的文件在对话 inbox 里,派出的任务里也有一份:两个工作区都试
        assertTrue(refs.all { it.workspaces == listOf("parent", "child1") })
        assertTrue(refs.all { it.item.id.startsWith("u") })
    }

    @Test fun sharedFilesAndGeneratedMediaAreListed() {
        val records = listOf(
            Turn("Faz o relatório", "Feito", "succeeded",
                photos = listOf(GeneratedPhoto("/workspace/out/image/poster.png")),
                videos = listOf(GeneratedVideo("/workspace/out/video/clip.mp4")),
                audios = listOf(GeneratedAudio("/workspace/out/audio/voz.mp3")),
            ) to listOf(SharedFile("relatorio.pdf", 123, "Download/Mika/relatorio.pdf", "content://x")),
        )
        val refs = deskItemRefs("parent", records)
        assertEquals(listOf("relatorio.pdf", "poster.png", "clip.mp4", "voz.mp3"), refs.map { it.item.name })
        assertEquals(listOf("file", "image", "video", "audio"), refs.map { it.item.kind })
        assertEquals(123L, refs[0].item.size)
        assertEquals("content://x", refs[0].uri)
    }

    @Test fun idsAreStableAndDuplicatesCollapse() {
        val userText = AttachmentLines.composeBytes(
            "", listOf("/workspace/inbox/conversa.pdf" to 1L, "/workspace/inbox/conversa.pdf" to 1L),
        )
        val records = listOf(Turn(userText, "", "desk") to emptyList<SharedFile>())
        val first = deskItemRefs("parent", records)
        val second = deskItemRefs("parent", records)
        assertEquals(1, first.size)
        assertEquals(first.map { it.item.id }, second.map { it.item.id })
    }
}
