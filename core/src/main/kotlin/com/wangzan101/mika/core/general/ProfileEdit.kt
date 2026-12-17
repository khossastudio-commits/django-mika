package com.wangzan101.mika.core.general

import com.wangzan101.mika.core.learn.memory.ProfileChange
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.AgentTool
import com.wangzan101.mika.core.tool.ArgError
import com.wangzan101.mika.core.tool.Args
import com.wangzan101.mika.core.tool.Risk
import com.wangzan101.mika.core.tool.ToolContext
import com.wangzan101.mika.core.tool.ToolDef
import com.wangzan101.mika.core.tool.ToolExecution
import com.wangzan101.mika.core.tool.Verb
import com.wangzan101.mika.core.tool.fail
import com.wangzan101.mika.core.tool.ok
import com.wangzan101.mika.core.tool.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

/** 只接受本轮用户原话支持的画像修改，失败时带出现有条目供用户选择。 */
internal object ProfileEdit : AgentTool {
    override val verb = Verb.ProfileEdit
    override val risk = Risk.Read
    override val def = ToolDef("profile_edit", Prompts.tool("profile_edit"), mapOf(
        "op" to str("add, replace, or delete", listOf("add", "replace", "delete")),
        "text" to str("For add: one sentence. For replace: new text for the matched segment."),
        "match" to str("For replace or delete: unique exact segment of an existing profile sentence."),
        "quote" to str("User's exact words in this run supporting this change."),
    ), listOf("op", "quote"))

    override fun available(ctx: ToolContext) = ctx.config.profile != null && ctx.config.utterances != null

    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution {
        val op = a.str("op")!!
        val quote = a.str("quote", max = 1000)!!
        val utterances = ctx.config.utterances!!
        if (!utterances.contains(quote)) return fail("quote_not_from_user", "The quote must be exact user words from this run.")
        val text = a.str("text", max = 160)
        val match = a.str("match", max = 160)
        if (op in setOf("add", "replace") && text == null) throw ArgError("text", "required")
        if (op in setOf("replace", "delete") && match == null) throw ArgError("match", "required")
        if (text != null && utterances.unsupportedSpecifics(text, quote).isNotEmpty())
            return fail("content_not_from_user", "The new profile text must be supported by the user's words.")
        val profile = ctx.config.profile!!
        // 落盘失败要如实报没存上,不能让异常冒充成别的错误、更不能假装成功
        val change = try {
            when (op) {
                "add" -> profile.add(text!!)
                "replace" -> profile.replace(match!!, text!!)
                "delete" -> profile.delete(match!!)
                else -> throw ArgError("op", "must be add, replace or delete")
            }
        } catch (e: ArgError) {
            throw e
        } catch (e: Exception) {
            return fail("profile_unavailable",
                "The profile could not be written on the phone, so nothing was saved. Tell the user honestly it was not saved and they can try again.")
        }
        return when (change) {
            // Applied 是写后读回核对过的(见 ProfileStore.writeVerified)
            is ProfileChange.Applied -> ok {
                put("applied", true); put("verified", true)
                change.entry?.let { put("id", it.id) }; put("effective", "next_run")
            }
            is ProfileChange.Rejected -> fail(change.code, when (change.code) {
                "write_failed" -> "The profile write did not persist on the phone, so nothing was saved. Tell the user honestly it was not saved and they can try again."
                "invalid_sentence" -> "Profile entries are one sentence of at most 160 characters. Nothing was saved; retry with a single shorter sentence."
                else -> "Profile change rejected. Existing entries: " + change.existing.joinToString(" | ") { it.text }
            })
        }
    }
}
