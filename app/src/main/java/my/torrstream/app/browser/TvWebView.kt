package my.torrstream.app.browser

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeProvider
import android.webkit.WebView

/**
 * WebView, который отдаёт дерево доступности только тем, кто умеет его читать.
 *
 * Chromium строит дерево доступности страницы, как только кто-то запросит у WebView
 * [getAccessibilityNodeProvider] и начнёт читать узлы, и потом обновляет его на каждом
 * кадре. На слабых ТВ это заметная доля кадра: на TCL P725 с подключённым UiAutomation
 * ~1,8 с из 25 с прокрутки каталога и открытия карточки, до 200 мс в одном кадре.
 * Читают дерево не только дикторы: UiAutomation (monkey, uiautomator, приложения-
 * «пульты»), которого нет в списке включённых служб. Служба без доступа к окнам
 * (KeepAliveService у MonoServer) дерево сама не включает — Chromium её отсеивает.
 *
 * Поэтому дерево отдаётся, только если включён экранный диктор (touch exploration)
 * или служба с доступом к содержимому окон (canRetrieveWindowContent): TalkBack,
 * Switch Access и подобные. Остальным WebView виден как обычный View без детей.
 * Состояние пересчитывается, когда службы включают и выключают; ниже API 33 новая
 * служба без touch exploration, включённая при открытом окне, увидит страницу после
 * смены фокуса окна.
 *
 * Если диктор выключат при открытом приложении, Chromium, уже включивший дерево,
 * сам его не отключит — оно уйдёт при следующем запуске.
 *
 * Проверять работу с диктором через `uiautomator dump` нельзя: пока подключён
 * UiAutomation, система приостанавливает все службы, в том числе TalkBack, и WebView
 * в дампе выходит пустым. Смотреть надо на сам TalkBack или на трассу
 * (RenderFrameHostImpl::HandleAXEvents).
 */
class TvWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.webViewStyle,
) : WebView(context, attrs, defStyleAttr) {

    private val a11y: AccessibilityManager? =
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager

    /** Нужен ли кому-то из включённых служб доступ к содержимому страницы. */
    private var treeWanted = computeTreeWanted()

    private val stateListener = AccessibilityManager.AccessibilityStateChangeListener { refresh() }
    private val touchListener = AccessibilityManager.TouchExplorationStateChangeListener { refresh() }
    private val servicesListener: Any? =
        if (Build.VERSION.SDK_INT >= 33) AccessibilityManager.AccessibilityServicesStateChangeListener { refresh() }
        else null

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? {
        // Из конструктора WebView (поля ещё не заданы) treeWanted = false — дерева нет
        return if (treeWanted) super.getAccessibilityNodeProvider() else null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        a11y?.apply {
            addAccessibilityStateChangeListener(stateListener)
            addTouchExplorationStateChangeListener(touchListener)
            if (Build.VERSION.SDK_INT >= 33) {
                addAccessibilityServicesStateChangeListener(
                    servicesListener as AccessibilityManager.AccessibilityServicesStateChangeListener
                )
            }
        }
        refresh()
    }

    override fun onDetachedFromWindow() {
        a11y?.apply {
            removeAccessibilityStateChangeListener(stateListener)
            removeTouchExplorationStateChangeListener(touchListener)
            if (Build.VERSION.SDK_INT >= 33) {
                removeAccessibilityServicesStateChangeListener(
                    servicesListener as AccessibilityManager.AccessibilityServicesStateChangeListener
                )
            }
        }
        super.onDetachedFromWindow()
    }

    /** Ниже API 33 о новой службе при уже включённой доступности слушатели молчат. */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) refresh()
    }

    private fun refresh() {
        val wanted = computeTreeWanted()
        if (wanted == treeWanted) return
        treeWanted = wanted
        // Службе, которая уже смотрит на окно, — знак перечитать WebView: теперь у него есть дети
        if (wanted && a11y?.isEnabled == true) {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
    }

    private fun computeTreeWanted(): Boolean {
        val am = a11y ?: return true
        if (!am.isEnabled) return false
        if (am.isTouchExplorationEnabled) return true
        return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0 }
    }
}
