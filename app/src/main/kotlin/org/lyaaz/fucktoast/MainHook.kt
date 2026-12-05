package org.lyaaz.fucktoast

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainHook : XposedModule() {

    @Volatile
    private var isChromium = false
    private val exclusiveAccessBubbleHooked = AtomicBoolean(false)
    private val blockedToasts = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Toast, Boolean>()),
    )
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage()) return
        val classLoader = param.classLoader

        hookFirefoxDialog(classLoader)
        initChromiumHooks(classLoader)
        hookSplitClassLoader()
        hookToast()
    }

    // mozilla.components.feature.prompts.dialog.FullScreenNotificationDialog
    private fun hookFirefoxDialog(classLoader: ClassLoader) {
        runCatching {
            val dialogFragment = Class.forName(
                "androidx.fragment.app.DialogFragment",
                false,
                classLoader,
            )
            val fragmentManager = Class.forName(
                "androidx.fragment.app.FragmentManager",
                false,
                classLoader,
            )
            val showMethod = dialogFragment.getMethod("show", fragmentManager, String::class.java)
            hook(showMethod).intercept { chain ->
                if (chain.args[1] == FULLSCREEN_NOTIFICATION_TAG) {
                    null
                } else {
                    chain.proceed()
                }
            }
        }.onFailure {
            if (it !is ClassNotFoundException) {
                log(Log.ERROR, TAG, "Failed to hook DialogFragment.show", it)
            }
        }
    }

    private fun initChromiumHooks(classLoader: ClassLoader) {
        if (hookExclusiveAccessBubble(classLoader)) {
            return
        }
        if (!isChromium && isChromiumClassLoader(classLoader)) {
            isChromium = true
        }
    }

    // Chromium M135+/M140+: ExclusiveAccessBubble (Snackbar-based fullscreen exit notice)
    private fun hookExclusiveAccessBubble(classLoader: ClassLoader): Boolean {
        if (exclusiveAccessBubbleHooked.get()) return true
        val bubbleClass = try {
            Class.forName(EXCLUSIVE_ACCESS_BUBBLE_CLASS, false, classLoader)
        } catch (_: ClassNotFoundException) {
            return false
        }
        isChromium = true
        if (!exclusiveAccessBubbleHooked.compareAndSet(false, true)) return true
        var hooked = false
        for (method in bubbleClass.declaredMethods) {
            if ((method.name == "show" || method.name == "update") &&
                method.returnType == Void.TYPE
            ) {
                runCatching {
                    hook(method).intercept { null }
                    hooked = true
                }.onFailure {
                    log(Log.ERROR, TAG, "Failed to hook ExclusiveAccessBubble.${method.name}", it)
                }
            }
        }
        return hooked
    }

    // Handle Chromium isolated splits (e.g. Google Chrome App Bundle), where the "chrome"
    // feature split ClassLoader is installed on Application before Application.onCreate().
    private fun hookSplitClassLoader() {
        if (exclusiveAccessBubbleHooked.get()) return
        runCatching {
            val onCreateMethod = Application::class.java.getDeclaredMethod("onCreate")
            hook(onCreateMethod).intercept { chain ->
                val result = chain.proceed()
                if (!exclusiveAccessBubbleHooked.get()) {
                    val appClassLoader = (chain.thisObject as? Application)?.classLoader
                    if (appClassLoader != null) {
                        initChromiumHooks(appClassLoader)
                    }
                }
                result
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook Application.onCreate", it)
        }
    }

    // Firefox 132+ and Chromium FullscreenToast.AndroidToast
    private fun hookToast() {
        runCatching {
            val showMethod = Toast::class.java.getMethod("show")
            hook(showMethod).intercept { chain ->
                val toast = chain.thisObject as? Toast
                if (shouldBlockToast(toast)) {
                    if (toast != null) {
                        blockedToasts.add(toast)
                    }
                    null
                } else {
                    chain.proceed()
                }
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook Toast.show", it)
        }

        // Chromium's ToastManager registers a Toast.Callback after calling Toast.show() and
        // waits for onToastHidden() before displaying any subsequent toasts.
        runCatching {
            val addCallbackMethod =
                Toast::class.java.getMethod("addCallback", Toast.Callback::class.java)
            hook(addCallbackMethod).intercept { chain ->
                val result = chain.proceed()
                val toast = chain.thisObject as? Toast
                val callback = chain.args[0] as? Toast.Callback
                if (toast != null && callback != null && blockedToasts.remove(toast)) {
                    mainHandler.post { callback.onToastHidden() }
                }
                result
            }
        }.onFailure {
            log(Log.ERROR, TAG, "Failed to hook Toast.addCallback", it)
        }
    }

    private fun shouldBlockToast(toast: Toast?): Boolean {
        if (isChromium && toast != null && isChromiumFullscreenToastByProperties(toast)) {
            return true
        }
        val stackTrace = Thread.currentThread().stackTrace
        // Firefox 132+
        if (stackTrace.any { it.methodName.startsWith("fullScreenChanged") }) {
            return true
        }
        if (!isChromium || toast == null) {
            return false
        }
        return isChromiumFullscreenToastFallback(toast, stackTrace)
    }

    @Suppress("DEPRECATION")
    private fun isChromiumFullscreenToastByProperties(toast: Toast): Boolean {
        // FullscreenToast.AndroidToast explicitly configures LENGTH_LONG with
        // setGravity(Gravity.BOTTOM | Gravity.CENTER, 0, 0) (survives R8 and resource obfuscation).
        return toast.duration == Toast.LENGTH_LONG &&
            toast.gravity == FULLSCREEN_TOAST_GRAVITY &&
            toast.xOffset == 0 &&
            toast.yOffset == 0
    }

    @Suppress("DEPRECATION")
    private fun isChromiumFullscreenToastFallback(
        toast: Toast,
        stackTrace: Array<StackTraceElement>,
    ): Boolean {
        // Fallback for unobfuscated Chromium forks with customized gravity/duration.
        if (stackTrace.any {
                it.className.contains("FullscreenToast") ||
                    it.className.contains("FullscreenHtmlApiHandler")
            }
        ) {
            return true
        }
        // Fallback for forks with unobfuscated resource names and customized gravity/duration.
        val view = toast.view ?: return false
        return matchesChromiumFullscreenString(view)
    }

    @SuppressLint("DiscouragedApi")
    private fun matchesChromiumFullscreenString(view: View): Boolean {
        val text = extractToastText(view)?.toString() ?: return false
        if (text.isEmpty()) return false
        val context = view.context ?: return false
        val resources = context.resources ?: return false
        val packageName = context.packageName ?: return false
        return CHROMIUM_FULLSCREEN_STRING_NAMES.any { name ->
            val resId = resources.getIdentifier(name, "string", packageName)
            resId != 0 && runCatching {
                resources.getText(resId).toString() == text
            }.getOrDefault(false)
        }
    }

    private fun extractToastText(view: View?): CharSequence? {
        return when (view) {
            null -> null
            is TextView -> view.text
            is ViewGroup -> {
                for (i in 0 until view.childCount) {
                    extractToastText(view.getChildAt(i))?.let { return it }
                }
                null
            }
            else -> null
        }
    }

    private fun isChromiumClassLoader(classLoader: ClassLoader): Boolean {
        return CHROMIUM_MARKER_CLASSES.any { className ->
            try {
                Class.forName(className, false, classLoader)
                true
            } catch (_: ClassNotFoundException) {
                false
            }
        }
    }

    companion object {
        private const val TAG = "FuckToast"
        private const val FULLSCREEN_NOTIFICATION_TAG =
            "mozac_feature_prompts_full_screen_notification_dialog"
        private const val EXCLUSIVE_ACCESS_BUBBLE_CLASS =
            "org.chromium.chrome.browser.ui.ExclusiveAccessBubble"
        private const val FULLSCREEN_TOAST_GRAVITY = Gravity.BOTTOM or Gravity.CENTER
        private val CHROMIUM_MARKER_CLASSES = arrayOf(
            "org.chromium.components.embedder_support.delegate.WebContentsDelegateAndroid",
            "org.chromium.chrome.browser.base.SplitChromeApplication",
            "org.chromium.base.ApplicationStatus",
        )
        private val CHROMIUM_FULLSCREEN_STRING_NAMES = arrayOf(
            "immersive_fullscreen_api_notification",
            "immersive_fullscreen_gesture_navigation_mode_api_notification",
            "immersive_fullscreen_api_notification_automotive",
            "fullscreen_api_notification",
        )
    }
}
