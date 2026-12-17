package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.wangzan101.mika.core.device.access.AppAccessPolicy
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.Verification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Controlo Legacy para Android 8–11 (API 26–30), onde não há ecrã virtual de fundo
 * nem depuração sem fio: as apps abrem por Intent normal na tela real do utilizador
 * e a leitura/clique/escrita faz-se pelo serviço de acessibilidade clássico
 * ([ScreenAccessibility] + [ScreenReader], os mesmos do caminho moderno).
 *
 * Limites honestos: tudo acontece na tela principal (o utilizador vê), sem screenshot
 * (takeScreenshot é API 30+), sem shell/helper, sem cópias de outro utilizador.
 * Sem acessibilidade ligada, abrir apps continua a funcionar; ler/operar não.
 */
class LegacyScreenPort(
    private val context: Context,
    private val width: Int,
    private val height: Int,
    override val appAccess: AppAccessPolicy = AppAccessPolicy.ALLOW,
) : ScreenPort {

    private val ids = NodeIds()
    @Volatile private var lastPackage: String? = null

    private fun a11y(): ScreenAccessibility? = ScreenAccessibility.instance.value

    private fun a11yOff() = ActionResult.Failed(
        "phone_unavailable",
        "Legacy control (Android 8-11): the app can be opened, but reading or operating " +
            "the screen needs Mika's accessibility service. Ask the user to turn it on in " +
            "Settings > Accessibility > Django Mika (Mika settings > Phone control has a " +
            "guided button). Do NOT mention Wireless debugging: it does not exist on Android 8.",
    )

    // ---------- abrir apps / links: Intent directo, sem helper ----------

    override suspend fun openApp(packageName: String, cold: Boolean): ActionResult = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val intent = pm.getLaunchIntentForPackage(packageName)
            ?: return@withContext ActionResult.Failed("app_not_found")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        try {
            context.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            return@withContext ActionResult.Failed("app_not_found")
        } catch (e: SecurityException) {
            return@withContext ActionResult.Failed("app_not_found", e.message)
        }
        lastPackage = packageName
        // Confirmar pela acessibilidade quando ela existe; sem ela, o Intent foi entregue
        // mas não fingimos verificação.
        val service = a11y()
        if (service == null) {
            return@withContext ActionResult.Ok(
                changed = true,
                hint = "Opened on the user's real screen via a normal Android intent (legacy " +
                    "control, Android 8-11: no background virtual display). Accessibility is " +
                    "off, so the screen cannot be read or operated until the user enables " +
                    "Django Mika in Settings > Accessibility.",
            )
        }
        var foreground: String? = null
        repeat(25) {
            foreground = ScreenReader.topPackage(service.windowsOn(Display.DEFAULT_DISPLAY))
            if (foreground == packageName) return@repeat
            delay(200)
        }
        if (foreground == packageName) {
            ActionResult.Ok(changed = true, hint = LEGACY_HINT)
        } else {
            ActionResult.Ok(
                changed = true,
                appSwitched = foreground,
                hint = "Launch intent sent on the user's real screen (legacy control), but " +
                    "the foreground app read via accessibility is ${foreground ?: "unknown"}, " +
                    "not $packageName yet. Observe before acting; do not launch again blindly.",
            )
        }
    }

    override suspend fun openLink(action: String?, uri: String?, packageName: String?): ActionResult =
        withContext(Dispatchers.IO) {
            val intent = Intent(action ?: Intent.ACTION_VIEW).apply {
                uri?.let { data = Uri.parse(it) }
                packageName?.let { setPackage(it) }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (context.packageManager.queryIntentActivities(intent, 0).isEmpty()) {
                return@withContext ActionResult.Failed("link_unresolved")
            }
            try {
                context.startActivity(intent)
                ActionResult.Ok(changed = true, hint = LEGACY_HINT)
            } catch (e: ActivityNotFoundException) {
                ActionResult.Failed("link_unresolved")
            } catch (e: SecurityException) {
                ActionResult.Failed("invalid_link", e.message)
            }
        }

    override suspend fun shareText(packageName: String, text: String): ActionResult = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
            setPackage(packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (context.packageManager.queryIntentActivities(intent, 0).isEmpty()) {
            return@withContext ActionResult.Failed("cannot_share")
        }
        try {
            context.startActivity(intent)
            lastPackage = packageName
            ActionResult.Ok(changed = true, hint = "Share screen opened on the user's real screen; nothing was sent. $LEGACY_HINT")
        } catch (e: ActivityNotFoundException) {
            ActionResult.Failed("cannot_share")
        }
    }

    // ---------- ler a tela real ----------

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val service = a11y() ?: return@withContext ScreenSnapshot(
            snapshotId(), lastPackage, emptyList(), width, height, hasWindow = false,
        )
        val read = ScreenReader.read(service.windowsOn(Display.DEFAULT_DISPLAY), width, height)
        val id = snapshotId()
        ids.put(NodeSnapshot(id, read.entries))
        ScreenSnapshot(
            snapshotId = id,
            packageName = read.topPackage,
            elements = read.entries.map { it.element },
            width = width,
            height = height,
            hasWindow = read.anyAppWindow,
            windows = read.windows,
            unreadableApp = if (read.entries.isEmpty()) read.topPackage else null,
        )
    }

    override suspend fun screenshotPng(): ByteArray? = null // takeScreenshot é API 30+

    override suspend fun listApps(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        launchableApps(context.packageManager, context.packageName)
    }

    // ---------- operar: nós de acessibilidade + gestos na tela principal ----------

    private fun entry(ref: String, snapshotId: String): NodeEntry? =
        (ids.lookup(ref, snapshotId) as? NodeIds.Lookup.Current)?.entry

    private fun stale() = ActionResult.Failed("ref_expired", "Observe again and use a fresh ref.")

    private suspend fun tapNode(node: AccessibilityNodeInfo, x: Int, y: Int): ActionResult {
        val clickable = node.selfAndAncestors(8).firstOrNull { it.isClickable }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return ActionResult.Ok(changed = true)
        }
        val service = a11y() ?: return a11yOff()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return if (service.gesture(Display.DEFAULT_DISPLAY, path, 60)) ActionResult.Ok(changed = true)
        else ActionResult.Failed("gesture_failed")
    }

    override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
        if (a11y() == null) return a11yOff()
        val e = entry(ref, snapshotId) ?: return stale()
        return tapNode(e.node, e.element.centerX, e.element.centerY)
    }

    override suspend fun tapXY(x: Int, y: Int): ActionResult {
        val service = a11y() ?: return a11yOff()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return if (service.gesture(Display.DEFAULT_DISPLAY, path, 60)) ActionResult.Ok(changed = true)
        else ActionResult.Failed("gesture_failed")
    }

    override suspend fun doubleTapRef(ref: String, snapshotId: String): ActionResult {
        val e = entry(ref, snapshotId) ?: return stale()
        return doubleTapXY(e.element.centerX, e.element.centerY)
    }

    override suspend fun doubleTapXY(x: Int, y: Int): ActionResult {
        val service = a11y() ?: return a11yOff()
        return if (service.taps(Display.DEFAULT_DISPLAY, x.toFloat(), y.toFloat(), 2, 60, 60)) {
            ActionResult.Ok(changed = true)
        } else ActionResult.Failed("gesture_failed")
    }

    override suspend fun longPressRef(ref: String, snapshotId: String, holdMs: Long): ActionResult {
        if (a11y() == null) return a11yOff()
        val e = entry(ref, snapshotId) ?: return stale()
        val target = e.node.selfAndAncestors(8).firstOrNull { it.isLongClickable }
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
            return ActionResult.Ok(changed = true)
        }
        return longPressXY(e.element.centerX, e.element.centerY, holdMs)
    }

    override suspend fun longPressXY(x: Int, y: Int, holdMs: Long): ActionResult {
        val service = a11y() ?: return a11yOff()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        return if (service.gesture(Display.DEFAULT_DISPLAY, path, holdMs.coerceAtLeast(400))) {
            ActionResult.Ok(changed = true)
        } else ActionResult.Failed("gesture_failed")
    }

    private fun focusedEditable(service: ScreenAccessibility): AccessibilityNodeInfo? =
        service.windowsOn(Display.DEFAULT_DISPLAY).asSequence()
            .mapNotNull { it.root }
            .flatMap { it.breadthFirst(2_000) }
            .firstOrNull { it.isFocused && ScreenReader.canSetText(it) }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override suspend fun typeText(ref: String?, snapshotId: String?, text: String): ActionResult {
        val service = a11y() ?: return a11yOff()
        val node = when {
            ref != null && snapshotId != null -> entry(ref, snapshotId)?.node ?: return stale()
            else -> focusedEditable(service)
                ?: return ActionResult.Failed("no_focused_field", "Tap a text field first, then type.")
        }
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!setText(node, text)) {
            // Alguns campos só aceitam colar: tenta ACTION_PASTE via clipboard não é feito aqui
            // para não roubar o clipboard do utilizador sem necessidade; reporta honestamente.
            return ActionResult.Failed("type_failed", "The field refused ACTION_SET_TEXT (legacy control).")
        }
        val readBack = ScreenReader.fieldText(node)
        return ActionResult.Ok(
            changed = true,
            secret = node.isPassword,
            verification = when {
                node.isPassword || readBack == null -> Verification.UNKNOWN
                readBack == text -> Verification.MATCH
                else -> Verification.MISMATCH
            },
        )
    }

    override suspend fun clearText(ref: String?, snapshotId: String?): ActionResult =
        typeText(ref, snapshotId, "")

    override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean): ActionResult {
        val service = a11y() ?: return a11yOff()
        val node = if (ref != null && snapshotId != null) {
            entry(ref, snapshotId)?.node ?: return stale()
        } else {
            service.windowsOn(Display.DEFAULT_DISPLAY).asSequence()
                .mapNotNull { it.root }
                .flatMap { it.breadthFirst(2_000) }
                .firstOrNull { it.isScrollable && it.isVisibleToUser }
        }
        val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (node != null && node.performAction(action)) return ActionResult.Ok(changed = true)
        // Fallback: swipe vertical no centro da tela real.
        val x = width / 2
        val y1 = if (down) height * 3 / 4 else height / 4
        val y2 = if (down) height / 4 else height * 3 / 4
        return swipe(x, y1, x, y2, 350)
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): ActionResult {
        val service = a11y() ?: return a11yOff()
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return if (service.gesture(Display.DEFAULT_DISPLAY, path, durationMs.coerceAtLeast(50))) {
            ActionResult.Ok(changed = true)
        } else ActionResult.Failed("gesture_failed")
    }

    override suspend fun gesture(paths: List<List<Pair<Int, Int>>>, durationMs: Long): ActionResult {
        val service = a11y() ?: return a11yOff()
        val androidPaths = paths.filter { it.isNotEmpty() }.map { points ->
            Path().apply {
                moveTo(points.first().first.toFloat(), points.first().second.toFloat())
                points.drop(1).forEach { (x, y) -> lineTo(x.toFloat(), y.toFloat()) }
            }
        }
        if (androidPaths.isEmpty()) return ActionResult.Failed("invalid_arguments")
        return if (service.gesture(Display.DEFAULT_DISPLAY, androidPaths, durationMs.coerceAtLeast(50))) {
            ActionResult.Ok(changed = true)
        } else ActionResult.Failed("gesture_failed")
    }

    override suspend fun back(): ActionResult = global(AccessibilityService.GLOBAL_ACTION_BACK)

    /** Home/recents do caminho Legacy (não há ferramentas dedicadas; usados via pressKey). */
    suspend fun home(): ActionResult = global(AccessibilityService.GLOBAL_ACTION_HOME)
    suspend fun recents(): ActionResult = global(AccessibilityService.GLOBAL_ACTION_RECENTS)

    private fun global(action: Int): ActionResult {
        val service = a11y() ?: return a11yOff()
        return if (service.performGlobalAction(action)) ActionResult.Ok(changed = true)
        else ActionResult.Failed("gesture_failed")
    }

    override suspend fun pressKey(keyCode: Int): ActionResult {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK -> back()
            KeyEvent.KEYCODE_HOME -> home()
            KeyEvent.KEYCODE_APP_SWITCH -> recents()
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                // Sem IME action em API 26: clica no botão de acção visível se existir,
                // senão diz honestamente que não deu.
                val service = a11y() ?: return a11yOff()
                val field = focusedEditable(service)
                val imeAction = field?.let {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        it.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    } else false
                } ?: false
                if (imeAction) ActionResult.Ok(changed = true)
                else ActionResult.Failed(
                    "unsupported",
                    "Enter key injection needs the helper (Android 12+). On legacy control, " +
                        "tap the on-screen search/send button instead.",
                )
            }
            KeyEvent.KEYCODE_DEL -> {
                val service = a11y() ?: return a11yOff()
                val field = focusedEditable(service)
                    ?: return ActionResult.Failed("no_focused_field")
                val current = ScreenReader.fieldText(field).orEmpty()
                if (current.isEmpty()) ActionResult.Ok(changed = false)
                else if (setText(field, current.dropLast(1))) ActionResult.Ok(changed = true)
                else ActionResult.Failed("type_failed")
            }
            else -> ActionResult.Failed(
                "unsupported",
                "Key $keyCode injection needs the helper (Android 12+); legacy control " +
                    "supports back/home/recents, taps, gestures and text fields.",
            )
        }
    }

    override suspend fun waitStable(timeoutMs: Long): Boolean {
        val service = a11y() ?: return true
        val deadline = System.currentTimeMillis() + timeoutMs.coerceIn(0, 10_000)
        var lastHash: Long? = null
        var stableSince = System.currentTimeMillis()
        while (System.currentTimeMillis() < deadline) {
            val hash = ScreenReader.hash(service.windowsOn(Display.DEFAULT_DISPLAY))
            if (hash != lastHash) {
                lastHash = hash
                stableSince = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - stableSince >= 400) {
                return true
            }
            delay(120)
        }
        return abs(System.currentTimeMillis() - stableSince) >= 400
    }

    override fun uiChanges() = a11y()?.windowChanges() ?: kotlinx.coroutines.flow.emptyFlow()

    /** Pacotes das janelas da tela real, para a guarda de acesso a apps verificar acções. */
    suspend fun accessPackages(): List<String?> = withContext(Dispatchers.IO) {
        val service = a11y() ?: return@withContext emptyList()
        ScreenReader.contentWindows(service.windowsOn(Display.DEFAULT_DISPLAY))
            .map { it.root?.packageName?.toString() }
    }

    companion object {
        const val LEGACY_HINT =
            "Legacy control (Android 8-11): this is the user's real screen, not a background " +
                "virtual display. The user sees every action. Sensitive actions still need " +
                "their confirmation. Wireless debugging and the phone helper do not exist here."
    }
}
