package com.wangzan101.mika.chat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.settings.RecommendedTask
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaMotion
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalTime

/**
 * 空对话:顶栏和输入框之间上下左右居中,两行问候(按时段的「早上好」和「想让 Mika 做什么？」),下面三条示例。
 * 示例是细线框胶囊、灰色线条小图标,整页没有彩色;三条是动态建议(本地池,按时段/信号轮换,见 DynamicSuggestions),推广只是其中低权重的一类。
 * 键盘弹起时示例收起,输入框上方只剩问候。点示例把提示词填进输入框。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmptyState(
    conversation: String?,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false,
    /** 输入框此刻有焦点:失焦的那一刻示例就回来,不等收键盘的动画放完。 */
    fieldFocused: Boolean = false,
    onPick: (RecommendedTask) -> Unit,
) {
    val c = MikaTheme.colors
    val context = LocalContext.current
    val hour = remember(conversation) { LocalTime.now().hour }
    // Sugestões dinâmicas: rodam a cada abertura (contador em prefs) e a cada
    // toque em «Outras sugestões»; nunca o mesmo trio seguido (ver DynamicSuggestions).
    var refresh by remember(conversation) { mutableIntStateOf(0) }
    // Mantém o trio anterior visível enquanto o seguinte carrega (sem piscar no refresh).
    var ideas by remember(conversation) { mutableStateOf(emptyList<Idea>()) }
    LaunchedEffect(conversation, refresh) {
        ideas = withContext(Dispatchers.IO) { loadEmptyIdeas(context) }
    }
    // 键盘动画的目标高度:开始收起时它先变 0(焦点还在),示例跟着这一刻回来,和收键盘的动画一起放
    val keyboardStaying = WindowInsets.imeAnimationTarget.getBottom(LocalDensity.current) > 0
    val typing = fieldFocused && keyboardStaying
    Column(
        modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(ChatCopy.greeting(hour), style = EmptyGreeting, color = c.ink, textAlign = TextAlign.Center)
        Text(ChatCopy.EMPTY_PROMPT, style = EmptyGreeting, color = c.ink, textAlign = TextAlign.Center)
        // Apresentação do Django Mika: só na conversa nova/vazia, some com a primeira mensagem.
        Text(
            ChatCopy.WELCOME,
            style = EmptyIdeaText,
            color = c.ink2,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 14.dp).widthIn(max = 340.dp).testTag("empty-welcome"),
        )
        AnimatedVisibility(
            visible = !typing && ideas.isNotEmpty(),
            enter = if (reduceMotion) EnterTransition.None else fadeIn(tween(240, easing = MikaMotion.Decelerate)) + expandVertically(tween(320, easing = MikaMotion.Decelerate)),
            exit = if (reduceMotion) ExitTransition.None else fadeOut(tween(160)) + shrinkVertically(tween(320, easing = MikaMotion.Decelerate)),
        ) {
            Column(
                Modifier.padding(top = 26.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                ideas.forEach { idea ->
                    IdeaChip(idea) {
                        idea.promoId?.let { PromoSeen.mark(context, it) }
                        idea.feature?.let { SuggestionPrefs.markFeatureUsed(context, it) }
                        onPick(idea.task)
                    }
                }
                // Rodar para outro trio sem sair do ecrã.
                Row(
                    Modifier.clip(RoundedCornerShape(19.dp))
                        .clickable(role = Role.Button) { refresh++ }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .testTag("empty-ideas-refresh"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(MikaIcons.Refresh, null, Modifier.size(14.dp), tint = c.ink3)
                    Spacer(Modifier.width(6.dp))
                    Text(tr(R.string.chat_sug_refresh), style = EmptyIdeaText, color = c.ink3, maxLines = 1)
                }
            }
        }
    }
}

/** 一条示例:细线框胶囊,左边灰色线条小图标,一行放不下就省略。 */
@Composable
private fun IdeaChip(idea: Idea, onClick: () -> Unit) {
    val c = MikaTheme.colors
    val shape = RoundedCornerShape(19.dp)
    Row(
        Modifier.widthIn(max = 340.dp).heightIn(min = 38.dp).clip(shape)
            .border(1.dp, c.hair, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 15.dp, top = 8.dp, bottom = 8.dp)
            .testTag("empty-idea"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(idea.icon, null, Modifier.size(16.dp), tint = c.ink3)
        Spacer(Modifier.width(8.dp))
        Text(idea.task.title, style = EmptyIdeaText, color = c.ink2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ---------- 一问一答 ----------
