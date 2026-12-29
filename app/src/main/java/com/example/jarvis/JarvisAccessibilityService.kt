package com.example.jarvis

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.Locale

/**
 * User-enabled bridge for screen actions. Android requires the user to enable this
 * service explicitly in Settings; the app never enables it or hides its status.
 */
class JarvisAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        refreshPackageFilter()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen contents are deliberately not collected or logged. The service
        // only acts on a selected app when an explicit user command arrives.
    }

    private fun isAllowedWindow(root: AccessibilityNodeInfo): Boolean =
        GarusAppAccess.isAllowed(this, root.packageName?.toString())

    private fun requireAllowedWindow(root: AccessibilityNodeInfo): String? {
        val packageName = root.packageName?.toString()
        return if (GarusAppAccess.isAllowed(this, packageName)) null
        else "Сначала добавьте это приложение в настройки доступа Гаруса."
    }
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    private fun performCommand(raw: String): String? {
        val command = normalize(raw)

        when {
            command == "назад" || command == "вернись назад" || command == "нажми назад" -> {
                return result(performGlobalAction(GLOBAL_ACTION_BACK), "Возвращаюсь назад.", "Не удалось выполнить действие «Назад».")
            }
            command == "домой" || command == "на главный экран" || command == "сверни приложение" -> {
                return result(performGlobalAction(GLOBAL_ACTION_HOME), "Перехожу на главный экран.", "Не удалось перейти на главный экран.")
            }
            command.contains("последние приложения") || command == "открой список приложений" -> {
                return result(performGlobalAction(GLOBAL_ACTION_RECENTS), "Открываю последние приложения.", "Не удалось открыть список последних приложений.")
            }
            command.contains("открой уведомления") || command == "покажи уведомления" || command == "шторка уведомлений" -> {
                return result(performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS), "Открываю уведомления.", "Не удалось открыть шторку уведомлений.")
            }
            command.contains("быстрые настройки") || command == "открой шторку" -> {
                return result(performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS), "Открываю быстрые настройки.", "Не удалось открыть быстрые настройки.")
            }
            command.contains("заблокируй телефон") || command == "выключи экран" -> {
                return if (android.os.Build.VERSION.SDK_INT >= 28) {
                    result(performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN), "Блокирую экран.", "Не удалось заблокировать экран.")
                } else "Блокировка экрана через службу доступна на Android 9 и новее."
            }
            command.contains("сделай скриншот") || command.contains("создай скриншот") -> {
                return if (android.os.Build.VERSION.SDK_INT >= 28) {
                    result(performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT), "Делаю снимок экрана.", "Не удалось сделать снимок экрана.")
                } else "Снимок экрана через службу доступен на Android 9 и новее."
            }
        }

        if (command.startsWith("нажми ") || command.startsWith("кликни ") ||
            command.startsWith("выбери ") || command.startsWith("тапни ")) {
            val target = command
                .replace(Regex("^(нажми|кликни|выбери|тапни)\\s+"), "")
                .replace(Regex("^(на|по)\\s+"), "")
                .replace(Regex("^(кнопку|элемент)\\s+"), "")
                .trim()
            if (target.isBlank()) return "Скажите, на какой элемент нажать."
            val root = rootInActiveWindow ?: return "Сейчас не вижу активный экран."
            requireAllowedWindow(root)?.let { return it }
            val node = findTextNode(root, target)
                ?: return "Не нашёл на экране элемент «$target»."
            return if (clickNode(node)) "Нажал «$target»." else "Элемент «$target» найден, но Android не разрешил нажать на него."
        }

        if (command.startsWith("введи ") || command.startsWith("напечатай ") || command.startsWith("впиши ")) {
            val value = command.replace(Regex("^(введи|напечатай|впиши)\\s+"), "").trim()
            if (value.isBlank()) return "Скажите текст, который нужно ввести."
            val root = rootInActiveWindow ?: return "Сейчас не вижу активное поле ввода."
            requireAllowedWindow(root)?.let { return it }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: return "Сначала коснитесь поля ввода, куда нужно вставить текст."
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            return if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                "Ввёл текст."
            } else "Не удалось ввести текст в это поле."
        }

        if (command.contains("прокрути вниз") || command.contains("пролистай вниз") ||
            command.contains("листани вниз") || command.contains("свайп вниз")) {
            return scroll(forward = true)
        }
        if (command.contains("прокрути вверх") || command.contains("пролистай вверх") ||
            command.contains("листани вверх") || command.contains("свайп вверх")) {
            return scroll(forward = false)
        }
        return null
    }

    private fun scroll(forward: Boolean): String {
        val root = rootInActiveWindow ?: return "Сейчас не вижу активный экран."
        requireAllowedWindow(root)?.let { return it }
        val node = findScrollable(root)
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (node != null && node.performAction(action)) {
            return if (forward) "Прокручиваю вниз." else "Прокручиваю вверх."
        }

        val metrics = resources.displayMetrics
        val x = metrics.widthPixels / 2f
        val startY = if (forward) metrics.heightPixels * 0.78f else metrics.heightPixels * 0.28f
        val endY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.78f
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val gesture = android.accessibilityservice.GestureDescription.Builder()
            .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 350))
            .build()
        return if (dispatchGesture(gesture, null, null)) {
            if (forward) "Прокручиваю вниз." else "Прокручиваю вверх."
        } else "Не удалось прокрутить экран."
    }

    private fun findScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findScrollable(child)
            if (found != null) return found
        }
        return null
    }

    private fun findTextNode(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val label = normalize(node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty())
        if (label.isNotBlank() && (label == target || label.contains(target) ||
                (label.length >= 4 && target.contains(label)))) return node
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            val found = findTextNode(child, target)
            if (found != null) return found
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(10) {
            val item = current ?: return false
            if (item.isEnabled && item.isClickable && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            current = item.parent
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun result(ok: Boolean, success: String, failure: String): String = if (ok) success else failure

    companion object {
        @Volatile private var active: JarvisAccessibilityService? = null

        fun refreshPackageFilter() {
            val service = active ?: return
            val allowed = GarusAppAccess.selectedPackages(service).toMutableSet()
            // Keep the service reachable from the Garus settings screen as well;
            // other packages are filtered out by the explicit allowlist.
            allowed.add(service.packageName)
            val info = service.serviceInfo
            info.packageNames = allowed.toTypedArray()
            service.serviceInfo = info
        }

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, JarvisAccessibilityService::class.java).flattenToString()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
        }

        fun execute(context: Context, raw: String): String? {
            val command = normalize(raw)
            val uiCommand = command == "назад" || command == "вернись назад" ||
                command == "домой" ||
                command == "на главный экран" || command == "сверни приложение" ||
                command == "покажи уведомления" || command == "шторка уведомлений" ||
                command == "открой шторку" ||
                command.contains("последние приложения") || command == "открой список приложений" ||
                command.contains("открой уведомления") ||
                command.contains("быстрые настройки") ||
                command.contains("заблокируй телефон") || command == "выключи экран" ||
                command.contains("сделай скриншот") || command.contains("создай скриншот") ||
                command.startsWith("нажми ") || command.startsWith("кликни ") ||
                command.startsWith("выбери ") || command.startsWith("тапни ") ||
                command.startsWith("введи ") || command.startsWith("напечатай ") ||
                command.startsWith("впиши ") || command.contains("прокрути вниз") ||
                command.contains("пролистай вниз") || command.contains("листани вниз") ||
                command.contains("свайп вниз") || command.contains("прокрути вверх") ||
                command.contains("пролистай вверх") || command.contains("листани вверх") ||
                command.contains("свайп вверх")
            if (!uiCommand) return null
            if (!isEnabled(context)) {
                return "Для этой команды включите службу Гаруса в специальных возможностях Android."
            }
            val service = active ?: return "Служба управления включена, но Android ещё не подключил её. Попробуйте повторить команду."
            return service.performCommand(raw) ?: "Не удалось распознать действие на экране."
        }

        private fun normalize(value: String): String =
            Normalizer.normalize(value.lowercase(Locale("ru", "RU")), Normalizer.Form.NFD)
                .replace(Regex("\\p{Mn}+"), "")
                .replace('ё', 'е')
                .replace(Regex("[^\\p{L}\\p{N}: +]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
    }

    private fun normalize(value: String): String = Companion.normalize(value)
}
