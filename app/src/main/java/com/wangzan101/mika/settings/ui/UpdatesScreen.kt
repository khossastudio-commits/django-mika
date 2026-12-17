package com.wangzan101.mika.settings.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.R
import com.wangzan101.mika.about.CheckStatus
import com.wangzan101.mika.about.ContentCheck
import com.wangzan101.mika.about.ContentUpdates
import com.wangzan101.mika.about.UpdateSource
import com.wangzan101.mika.about.ui.UpdateDownloadControls
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Definições › Actualizações: estado, verificar agora, automático ligado/desligado,
 * última verificação e o que mudou — para o APK (GitHub Releases da fonte) e para
 * skills/prompts (manifesto com hash por ficheiro). Nada se instala nem se aplica
 * sem o toque do utilizador nesta página (e, no APK, outra confirmação do sistema).
 */
@Composable
internal fun UpdatesScreen(onBack: () -> Unit, scrollState: ScrollState? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as MikaApp
    val scope = rememberCoroutineScope()
    val updateState by app.updates.state.collectAsState()
    val autoOn by app.automaticUpdates.enabled.collectAsState()
    val source = remember { UpdateSource.current(context) }
    var sourceText by remember { mutableStateOf(source.slug) }
    var note by remember { mutableStateOf<String?>(null) }
    var contentCheck by remember { mutableStateOf<ContentCheck?>(null) }
    var contentBusy by remember { mutableStateOf(false) }
    var appliedVersion by remember {
        mutableStateOf(runCatching { ContentUpdates.create(context).appliedVersion() }.getOrNull())
    }
    val lastCheck = remember(updateState.manualRounds, updateState.latest) {
        val prefs = context.getSharedPreferences("updates-screen", 0)
        prefs.getLong("lastCheck", 0L).takeIf { it > 0 }
    }

    fun markChecked() {
        context.getSharedPreferences("updates-screen", 0).edit()
            .putLong("lastCheck", System.currentTimeMillis()).apply()
    }

    PageScaffold(stringResource(R.string.updates_title), onBack, scrollState = scrollState) {
        GroupCard {
            ListRow(MikaIcons.Download, stringResource(R.string.updates_current, BuildConfig.VERSION_NAME), first = true) {
                RowValue(source.slug)
            }
            ListRow(MikaIcons.Link, stringResource(R.string.updates_source, source.slug)) {
                RowValue(
                    stringResource(
                        R.string.updates_last_check,
                        lastCheck?.let { DateFormat.getDateTimeInstance().format(Date(it)) }
                            ?: stringResource(R.string.updates_never),
                    ),
                )
            }
            ListRow(
                MikaIcons.Spark, stringResource(R.string.updates_auto),
                stringResource(R.string.updates_auto_note),
            ) {
                MikaSwitch(autoOn, { app.automaticUpdates.setEnabled(it) }, Modifier.testTag("updates-auto"))
            }
        }
        Spacer(Modifier.height(12.dp))
        MikaButton(
            text = stringResource(
                if (updateState.status == CheckStatus.Checking) R.string.updates_checking
                else R.string.updates_check_now,
            ),
            onClick = { markChecked(); app.updates.checkInBackground() },
            modifier = Modifier.fillMaxWidth().testTag("updates-check"),
            enabled = updateState.status != CheckStatus.Checking,
        )
        Spacer(Modifier.height(12.dp))
        val release = updateState.update
        if (release != null) {
            Text(
                stringResource(R.string.updates_new_version, release.version),
                style = MikaType.BodyStrong, color = MikaTheme.colors.ink,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            if (release.notes.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(release.notes, style = MikaType.Body, color = MikaTheme.colors.ink2,
                    modifier = Modifier.padding(horizontal = 4.dp))
            }
            Spacer(Modifier.height(8.dp))
            // Descarregar/verificar SHA-256/assinatura e abrir o instalador: o mesmo
            // controlo da página Sobre; instalar pede sempre confirmação do sistema.
            UpdateDownloadControls(release)
        } else if (updateState.status == CheckStatus.Done) {
            FooterNote(stringResource(R.string.updates_up_to_date))
        }

        Spacer(Modifier.height(20.dp))
        Text(stringResource(R.string.updates_content_title), style = MikaType.BodyStrong,
            color = MikaTheme.colors.ink, modifier = Modifier.padding(horizontal = 4.dp))
        Spacer(Modifier.height(6.dp))
        FooterNote(
            appliedVersion?.let { stringResource(R.string.updates_content_applied, it) }
                ?: stringResource(R.string.updates_content_bundled),
        )
        Spacer(Modifier.height(8.dp))
        MikaButton(
            text = stringResource(R.string.updates_content_check),
            onClick = {
                if (contentBusy) return@MikaButton
                contentBusy = true; note = null
                scope.launch {
                    try {
                        markChecked()
                        contentCheck = ContentUpdates.create(context).check(source.manifestUrl)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { note = e.message }
                    finally { contentBusy = false }
                }
            },
            modifier = Modifier.fillMaxWidth().testTag("updates-content-check"),
            kind = ButtonKind.Secondary, enabled = !contentBusy,
        )
        contentCheck?.let { check ->
            Spacer(Modifier.height(8.dp))
            if (!check.hasChanges) {
                FooterNote(stringResource(R.string.updates_content_none))
            } else {
                FooterNote(stringResource(R.string.updates_content_changes, check.changes.size, check.removed.size))
                if (check.changelogPt.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(check.changelogPt, style = MikaType.Body, color = MikaTheme.colors.ink2,
                        modifier = Modifier.padding(horizontal = 4.dp))
                }
                val conflicts = check.changes.count { it.conflict }
                if (conflicts > 0) {
                    Spacer(Modifier.height(4.dp))
                    FooterNote(stringResource(R.string.updates_content_conflicts, conflicts))
                }
                Spacer(Modifier.height(8.dp))
                MikaButton(
                    text = stringResource(
                        if (conflicts > 0) R.string.updates_content_apply_force
                        else R.string.updates_content_apply,
                    ),
                    onClick = {
                        if (contentBusy) return@MikaButton
                        contentBusy = true; note = null
                        scope.launch {
                            try {
                                val base = "https://raw.githubusercontent.com/${source.slug}/main/core/src/main/resources"
                                val applied = ContentUpdates.create(context)
                                    .apply(check, base, force = conflicts > 0)
                                appliedVersion = applied.version
                                contentCheck = null
                                note = "applied:" + applied.version
                            } catch (e: CancellationException) { throw e }
                            catch (e: Exception) { note = e.message }
                            finally { contentBusy = false }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("updates-content-apply"),
                    enabled = !contentBusy,
                )
            }
        }
        if (appliedVersion != null) {
            Spacer(Modifier.height(8.dp))
            MikaButton(
                text = stringResource(R.string.updates_content_rollback),
                onClick = {
                    if (contentBusy) return@MikaButton
                    contentBusy = true
                    scope.launch {
                        try {
                            appliedVersion = ContentUpdates.create(context).rollback()
                            contentCheck = null
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { note = e.message }
                        finally { contentBusy = false }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                kind = ButtonKind.Text, size = ButtonSize.Medium, enabled = !contentBusy,
            )
        }

        Spacer(Modifier.height(20.dp))
        Text(stringResource(R.string.updates_source_edit), style = MikaType.BodyStrong,
            color = MikaTheme.colors.ink, modifier = Modifier.padding(horizontal = 4.dp))
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = sourceText, onValueChange = { sourceText = it },
            textStyle = MikaType.Body.copy(color = MikaTheme.colors.ink),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp).testTag("updates-source"),
            singleLine = true,
        )
        Spacer(Modifier.height(8.dp))
        MikaButton(
            text = stringResource(R.string.updates_source_save),
            onClick = {
                note = if (UpdateSource.save(context, sourceText) != null) "saved" else "invalid"
            },
            modifier = Modifier.fillMaxWidth(),
            kind = ButtonKind.Secondary, size = ButtonSize.Medium,
        )
        note?.let {
            Spacer(Modifier.height(8.dp))
            FooterNote(
                when {
                    it == "saved" -> stringResource(R.string.updates_source_saved)
                    it.startsWith("applied:") -> stringResource(R.string.updates_content_applied, it.removePrefix("applied:"))
                    it == "invalid" -> stringResource(R.string.updates_source_invalid)
                    else -> stringResource(R.string.updates_error, it)
                },
            )
        }
    }
}
