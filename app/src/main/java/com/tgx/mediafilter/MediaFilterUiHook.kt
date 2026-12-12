package com.tgx.mediafilter

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

object MediaFilterUiHook {
    private const val CAPSULE_TAG = "tgx_media_filter_capsule"

    private val hookedHostClasses: MutableSet<Class<*>> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val capsuleTouchByHost: MutableMap<ViewGroup, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile
    var applicationContext: Context? = null
        private set

    fun install(cl: ClassLoader) {
        hookApplicationContext()
        hookMediaRecyclerView(cl)
    }

    private fun hookApplicationContext() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        if (applicationContext == null) {
                            applicationContext = app.applicationContext
                        }
                    }
                }
            )
        }.onFailure {
            XposedBridge.log("${TdApiCompat.TAG} hookApplicationContext error: ${it.message}")
        }
    }

    private fun hookMediaRecyclerView(cl: ClassLoader) {
        val rvClass = ControllerBridge.getMediaRecyclerViewClass(cl) ?: return
        XposedBridge.hookAllConstructors(rvClass, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val rv = param.thisObject as? View ?: return
                if (applicationContext == null) {
                    applicationContext = rv.context.applicationContext
                }
                attachLifecycleListener(rv, cl)
            }
        })
        XposedBridge.log("${TdApiCompat.TAG} Hooked MediaRecyclerView constructors")
    }

    private fun attachLifecycleListener(rv: View, cl: ClassLoader) {
        var capsuleRef: WeakReference<TextView>? = null
        var hostContainerRef: WeakReference<FrameLayout>? = null
        var scrollListener: ViewTreeObserver.OnScrollChangedListener? = null
        var layoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var observerRef: WeakReference<ViewTreeObserver>? = null
        var attachedSession: ControllerSession? = null

        fun updateCapsuleUi(session: ControllerSession, capsule: TextView) {
            val state = session.filterState
            val active = state.isActive(session.isDedicatedVideoTab)
            val text = if (session.isScanning) {
                "筛选中 ${session.scannedPages}页·${session.matchedCount}条"
            } else if (session.resumeFromMessageId != 0L && session.matchedCount == 0 && state.needsClientDurationFilter(session.isDedicatedVideoTab)) {
                "已扫${session.scannedMessages}条(0)·点此续扫"
            } else {
                state.formatBadge(session.isDedicatedVideoTab)
            }
            capsule.text = text
            styleCapsule(capsule, active || session.isScanning, isNightMode(capsule.context))
        }

        fun syncVisibility() {
            val capsule = capsuleRef?.get() ?: return
            val host = hostContainerRef?.get()
            val shouldShow = isRecyclerVisibleOnScreen(rv) && (host == null || !isCoveredByOverlay(host))
            val targetVis = if (shouldShow) View.VISIBLE else View.GONE
            if (capsule.visibility != targetVis) {
                capsule.visibility = targetVis
            }
        }

        fun cleanup() {
            val obs = observerRef?.get()
            if (obs != null && obs.isAlive) {
                scrollListener?.let { obs.removeOnScrollChangedListener(it) }
                layoutListener?.let { obs.removeOnGlobalLayoutListener(it) }
                preDrawListener?.let { obs.removeOnPreDrawListener(it) }
            }
            observerRef = null
            scrollListener = null
            layoutListener = null
            preDrawListener = null

            val capsule = capsuleRef?.get()
            val container = hostContainerRef?.get()
            if (capsule != null && container != null) {
                container.removeView(capsule)
                capsuleTouchByHost.remove(container)
            }
            capsuleRef = null
            hostContainerRef = null
            attachedSession?.onStateUpdated = null
            attachedSession = null
        }

        rv.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                v.post {
                    if (!v.isAttachedToWindow) return@post
                    try {
                        val controller = ControllerBridge.resolveControllerFromRecyclerView(v, cl) ?: return@post
                        val session = ControllerBridge.getOrCreateSession(controller, v.context) ?: return@post
                        session.recyclerViewRef = WeakReference(v)
                        attachedSession = session

                        val host = findNearestFrameLayoutAncestor(v) ?: return@post
                        // Avoid duplicate capsule for the same MediaRecyclerView
                        capsuleRef?.get()?.let { old ->
                            hostContainerRef?.get()?.removeView(old)
                        }

                        hookHostInterceptTouch(host)

                        val capsule = createCapsuleView(v.context).apply {
                            tag = CAPSULE_TAG
                            setOnClickListener {
                                showFilterDialog(v.context, session)
                            }
                        }

                        val lp = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.BOTTOM or Gravity.END
                        ).apply {
                            val m = dp(v.context, 18)
                            val bottomInset = getNavigationBarInset(host)
                            setMargins(m, m, m, m + bottomInset)
                        }

                        host.addView(capsule, lp)
                        capsule.bringToFront()
                        capsuleRef = WeakReference(capsule)
                        hostContainerRef = WeakReference(host)

                        session.onStateUpdated = {
                            capsuleRef?.get()?.let { cap ->
                                updateCapsuleUi(session, cap)
                            }
                        }
                        updateCapsuleUi(session, capsule)

                        val vto = v.viewTreeObserver
                        if (vto.isAlive) {
                            val sListener = ViewTreeObserver.OnScrollChangedListener { syncVisibility() }
                            val lListener = ViewTreeObserver.OnGlobalLayoutListener { syncVisibility() }
                            val pListener = ViewTreeObserver.OnPreDrawListener {
                                syncVisibility()
                                true
                            }
                            vto.addOnScrollChangedListener(sListener)
                            vto.addOnGlobalLayoutListener(lListener)
                            vto.addOnPreDrawListener(pListener)
                            scrollListener = sListener
                            layoutListener = lListener
                            preDrawListener = pListener
                            observerRef = WeakReference(vto)
                        }
                        syncVisibility()
                    } catch (t: Throwable) {
                        XposedBridge.log("${TdApiCompat.TAG} onViewAttached error: ${t.message}")
                    }
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                cleanup()
            }
        })
    }

    /**
     * ProfileController.contentView overrides onInterceptTouchEvent() to intercept all touches
     * except children that are `instanceof CircleButton`, then forwards events to the ViewPager.
     * Hook its class so touches inside our visible capsule are never intercepted by the host.
     */
    private fun hookHostInterceptTouch(host: FrameLayout) {
        var cur: Class<*>? = host.javaClass
        var targetClass: Class<*>? = null
        while (cur != null && cur != FrameLayout::class.java && cur != ViewGroup::class.java) {
            val hasOverride = runCatching {
                cur.getDeclaredMethod("onInterceptTouchEvent", MotionEvent::class.java)
                true
            }.getOrDefault(false)
            if (hasOverride) {
                targetClass = cur
                break
            }
            cur = cur.superclass
        }
        val interceptClass = targetClass ?: return
        if (!hookedHostClasses.add(interceptClass)) return

        runCatching {
            XposedHelpers.findAndHookMethod(
                interceptClass,
                "onInterceptTouchEvent",
                MotionEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val group = param.thisObject as? ViewGroup ?: return
                        val ev = param.args.getOrNull(0) as? MotionEvent ?: return
                        when (ev.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                val hit = isTouchHittingVisibleCapsule(group, ev.x, ev.y)
                                capsuleTouchByHost[group] = hit
                                if (hit) {
                                    param.result = false
                                }
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (capsuleTouchByHost[group] == true) {
                                    param.result = false
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                if (capsuleTouchByHost.remove(group) == true) {
                                    param.result = false
                                }
                            }
                        }
                    }
                }
            )
            XposedBridge.log("${TdApiCompat.TAG} Hooked host onInterceptTouchEvent on ${interceptClass.name}")
        }.onFailure {
            XposedBridge.log("${TdApiCompat.TAG} hookHostInterceptTouch failed on ${interceptClass.name}: ${it.message}")
        }
    }

    private fun isTouchHittingVisibleCapsule(group: ViewGroup, x: Float, y: Float): Boolean {
        for (i in group.childCount - 1 downTo 0) {
            val child = group.getChildAt(i)
            if (child.tag == CAPSULE_TAG && child.visibility == View.VISIBLE && child.alpha > 0f) {
                val left = child.left + child.translationX
                val top = child.top + child.translationY
                if (x >= left && x < left + child.measuredWidth &&
                    y >= top && y < top + child.measuredHeight
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun isCoveredByOverlay(host: FrameLayout): Boolean {
        val directParent = host.parent as? ViewGroup
        if (directParent != null && hasCoveringLaterSibling(directParent, host)) {
            return true
        }

        // Walk up to BaseActivity.rootView (the direct child of android.R.id.content)
        // where PopupLayout / MediaViewController / ForceTouchView / Passcode attach as later siblings.
        var cur: View = host
        var parent = cur.parent
        while (parent is ViewGroup) {
            if (parent.id == android.R.id.content) {
                val baseRoot = cur as? ViewGroup ?: return false
                // Find the direct child of baseRoot on the path down to `host`
                var branch: View = host
                while (branch.parent is View && branch.parent !== baseRoot) {
                    branch = branch.parent as View
                }
                if (branch.parent === baseRoot && hasCoveringLaterSibling(baseRoot, branch)) {
                    return true
                }
                return false
            }
            cur = parent
            parent = cur.parent
        }
        return false
    }

    private fun hasCoveringLaterSibling(parent: ViewGroup, branchChild: View): Boolean {
        val idx = parent.indexOfChild(branchChild)
        if (idx < 0 || parent.width <= 0 || parent.height <= 0) return false
        val minCoverW = (parent.width * 0.5f).toInt()
        val minCoverH = (parent.height * 0.45f).toInt()
        for (i in idx + 1 until parent.childCount) {
            val sib = parent.getChildAt(i)
            if (sib.visibility == View.VISIBLE &&
                sib.alpha > 0.05f &&
                sib.width >= minCoverW &&
                sib.height >= minCoverH &&
                (sib !is ViewGroup || sib.childCount > 0)
            ) {
                return true
            }
        }
        return false
    }

    private fun findNearestFrameLayoutAncestor(view: View): FrameLayout? {
        var parent = view.parent
        while (parent is View) {
            if (parent is FrameLayout && parent.id != android.R.id.content) {
                return parent
            }
            parent = parent.parent
        }
        return null
    }

    private fun isRecyclerVisibleOnScreen(rv: View): Boolean {
        if (!rv.isAttachedToWindow || !rv.isShown || rv.width <= 0 || rv.height <= 0) return false
        val rect = Rect()
        if (!rv.getGlobalVisibleRect(rect)) return false
        val minW = minOf((rv.width * 0.4f).toInt(), dp(rv.context, 80))
        val minH = dp(rv.context, 40)
        return rect.width() >= minW && rect.height() >= minH
    }

    private fun getNavigationBarInset(view: View): Int {
        val insets = view.rootWindowInsets ?: return 0
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetBottom
        }
    }

    private fun createCapsuleView(context: Context): TextView {
        return TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            val ph = dp(context, 22)
            val pv = dp(context, 14)
            setPadding(ph, pv, ph, pv)
            minWidth = dp(context, 88)
            minHeight = dp(context, 48)
            elevation = dp(context, 4).toFloat()
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }
    }

    private fun styleCapsule(tv: TextView, active: Boolean, dark: Boolean) {
        val bgColor = when {
            active -> Color.parseColor("#2AABEE")
            dark -> Color.parseColor("#E6263240")
            else -> Color.parseColor("#F2FFFFFF")
        }
        val strokeColor = when {
            active -> Color.parseColor("#1A8AD8")
            dark -> Color.parseColor("#4D5B6B")
            else -> Color.parseColor("#D5DCE3")
        }
        val textColor = when {
            active -> Color.WHITE
            dark -> Color.parseColor("#F0F4F8")
            else -> Color.parseColor("#1D2733")
        }
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(tv.context, 28).toFloat()
            setColor(bgColor)
            setStroke(dp(tv.context, 1), strokeColor)
        }
        tv.background = drawable
        tv.setTextColor(textColor)
    }

    private fun showFilterDialog(rawContext: Context, session: ControllerSession) {
        val activity = unwrapActivity(rawContext)
        val dark = isNightMode(rawContext)
        val themeRes = if (dark) {
            android.R.style.Theme_DeviceDefault_Dialog_Alert
        } else {
            android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        }
        val dialogCtx = ContextThemeWrapper(activity ?: rawContext, themeRes)
        val isDedicatedVideo = session.isDedicatedVideoTab
        val currentState = session.filterState

        val root = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(dialogCtx, 18)
            setPadding(pad, dp(dialogCtx, 12), pad, dp(dialogCtx, 8))
        }

        val textPrimary = if (dark) Color.parseColor("#F1F5F9") else Color.parseColor("#1A202C")
        val textSecondary = if (dark) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")

        // 1. Media type section
        val typeTitle = TextView(dialogCtx).apply {
            text = if (isDedicatedVideo) "媒体类型（当前为独立视频标签页）" else "显示媒体类型"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        root.addView(typeTitle)

        val radioGroup = RadioGroup(dialogCtx).apply {
            orientation = RadioGroup.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(dialogCtx, 6)
                bottomMargin = dp(dialogCtx, 12)
            }
            layoutParams = lp
        }

        val rbAll = RadioButton(dialogCtx).apply { id = View.generateViewId(); text = "全部"; setTextColor(textPrimary) }
        val rbPhoto = RadioButton(dialogCtx).apply { id = View.generateViewId(); text = "仅图片"; setTextColor(textPrimary) }
        val rbVideo = RadioButton(dialogCtx).apply { id = View.generateViewId(); text = "仅视频"; setTextColor(textPrimary) }

        val rbLp = RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        radioGroup.addView(rbAll, rbLp)
        radioGroup.addView(rbPhoto, rbLp)
        radioGroup.addView(rbVideo, rbLp)

        if (isDedicatedVideo) {
            rbVideo.isChecked = true
            rbAll.isEnabled = false
            rbPhoto.isEnabled = false
        } else {
            when (currentState.mediaType) {
                MediaType.ALL -> rbAll.isChecked = true
                MediaType.PHOTO_ONLY -> rbPhoto.isChecked = true
                MediaType.VIDEO_ONLY -> rbVideo.isChecked = true
            }
        }
        root.addView(radioGroup)

        // 2. Video minimum duration section
        val durContainer = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.VERTICAL
        }

        val durTitle = TextView(dialogCtx).apply {
            text = "视频最小时长限制"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textPrimary)
        }
        durContainer.addView(durTitle)

        val durHint = TextView(dialogCtx).apply {
            text = "设为 0 秒表示不限制时长；仅在客户端按视频时长过滤，遇到大量短视频时会自动翻页扫描。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textSecondary)
            setPadding(0, dp(dialogCtx, 2), 0, dp(dialogCtx, 8))
        }
        durContainer.addView(durHint)

        // Custom minutes + seconds inputs
        val inputRow = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val minInput = EditText(dialogCtx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0"
            setText((currentState.minVideoDurationSec / 60).toString())
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
        }
        val minLabel = TextView(dialogCtx).apply {
            text = " 分 "
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        val secInput = EditText(dialogCtx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0"
            setText((currentState.minVideoDurationSec % 60).toString())
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
        }
        val secLabel = TextView(dialogCtx).apply {
            text = " 秒及以上"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }

        val editLp = LinearLayout.LayoutParams(dp(dialogCtx, 64), ViewGroup.LayoutParams.WRAP_CONTENT)
        inputRow.addView(minInput, editLp)
        inputRow.addView(minLabel)
        inputRow.addView(secInput, editLp)
        inputRow.addView(secLabel)
        durContainer.addView(inputRow)

        // Quick preset chips
        val presets = listOf(
            0 to "不限",
            15 to "15秒",
            30 to "30秒",
            60 to "1分钟",
            180 to "3分钟",
            300 to "5分钟",
            600 to "10分钟"
        )
        val presetRow1 = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(dialogCtx, 8), 0, dp(dialogCtx, 4))
        }
        val presetRow2 = LinearLayout(dialogCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(dialogCtx, 2), 0, dp(dialogCtx, 8))
        }
        presets.forEachIndexed { idx, (sec, label) ->
            val chip = TextView(dialogCtx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(textPrimary)
                gravity = Gravity.CENTER
                val ph = dp(dialogCtx, 10)
                val pv = dp(dialogCtx, 6)
                setPadding(ph, pv, ph, pv)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(dialogCtx, 14).toFloat()
                    setColor(if (dark) Color.parseColor("#334155") else Color.parseColor("#E2E8F0"))
                }
                setOnClickListener {
                    minInput.setText((sec / 60).toString())
                    secInput.setText((sec % 60).toString())
                    minInput.clearFocus()
                    secInput.clearFocus()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(dialogCtx, 6)
            }
            if (idx < 4) presetRow1.addView(chip, lp) else presetRow2.addView(chip, lp)
        }
        durContainer.addView(presetRow1)
        durContainer.addView(presetRow2)

        root.addView(durContainer)

        fun syncDurVisibility() {
            val showDur = isDedicatedVideo || !rbPhoto.isChecked
            durContainer.visibility = if (showDur) View.VISIBLE else View.GONE
        }
        syncDurVisibility()
        radioGroup.setOnCheckedChangeListener { _, _ -> syncDurVisibility() }

        // 3. Remember default checkbox
        val rememberBox = CheckBox(dialogCtx).apply {
            text = "记住此筛选条件（下次打开群组媒体默认应用）"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isChecked = FilterPrefs.isRememberEnabled(dialogCtx)
        }
        root.addView(rememberBox)

        // 4. Optional status / resume scan notice
        if (session.resumeFromMessageId != 0L && session.matchedCount == 0) {
            val resumeHint = TextView(dialogCtx).apply {
                text = "上次已扫描 ${session.scannedMessages} 条消息（${session.scannedPages} 页）未找到符合条件的结果，可点击「继续扫描更早消息」继续向下查找。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#F59E0B"))
                setPadding(0, dp(dialogCtx, 8), 0, 0)
            }
            root.addView(resumeHint)
        }

        val scrollView = ScrollView(dialogCtx).apply { addView(root) }

        val builder = AlertDialog.Builder(dialogCtx)
            .setTitle("媒体筛选")
            .setView(scrollView)
            .setPositiveButton("应用") { _, _ ->
                val selectedType = when {
                    isDedicatedVideo -> MediaType.VIDEO_ONLY
                    rbPhoto.isChecked -> MediaType.PHOTO_ONLY
                    rbVideo.isChecked -> MediaType.VIDEO_ONLY
                    else -> MediaType.ALL
                }
                val mins = minInput.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val secs = secInput.text?.toString()?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                val totalMinSec = if (selectedType == MediaType.PHOTO_ONLY) 0 else (mins * 60 + secs)

                val newState = FilterState(selectedType, totalMinSec)
                session.filterState = newState
                FilterPrefs.setRememberEnabled(dialogCtx, rememberBox.isChecked)
                if (rememberBox.isChecked) {
                    FilterPrefs.saveDefaultFilter(dialogCtx, newState, isDedicatedVideo)
                }
                session.notifyStateUpdated()
                val reloaded = ControllerBridge.triggerReload(session, continueDeepScan = false)
                XposedBridge.log(
                    "${TdApiCompat.TAG} Dialog Apply state=$newState remember=${rememberBox.isChecked} " +
                        "dedVideo=$isDedicatedVideo reloaded=$reloaded"
                )
                if (!reloaded) {
                    Toast.makeText(dialogCtx, "未找到刷新锚点，请下拉或重进该页面", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton("重置") { _, _ ->
                val resetState = FilterState(
                    mediaType = if (isDedicatedVideo) MediaType.VIDEO_ONLY else MediaType.ALL,
                    minVideoDurationSec = 0
                )
                session.filterState = resetState
                FilterPrefs.setRememberEnabled(dialogCtx, false)
                session.notifyStateUpdated()
                val reloaded = ControllerBridge.triggerReload(session, continueDeepScan = false)
                XposedBridge.log("${TdApiCompat.TAG} Dialog Reset dedVideo=$isDedicatedVideo reloaded=$reloaded")
            }

        if (session.resumeFromMessageId != 0L && session.matchedCount == 0) {
            builder.setNegativeButton("继续扫描更早消息") { _, _ ->
                ControllerBridge.triggerReload(session, continueDeepScan = true)
            }
        } else {
            builder.setNegativeButton("取消", null)
        }

        builder.show()
    }

    private fun unwrapActivity(context: Context): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private fun isNightMode(context: Context): Boolean {
        val flags = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return flags == Configuration.UI_MODE_NIGHT_YES
    }

    private fun dp(context: Context, value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
    }
}
