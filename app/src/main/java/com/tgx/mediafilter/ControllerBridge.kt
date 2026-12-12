package com.tgx.mediafilter

import android.os.Handler
import android.os.Looper
import android.view.View
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

data class ReloadAnchor(
    val client: Any,
    val sendMethod: Method,
    val originalQuery: Any,
    val originalHandler: Any,
    val originalExceptionHandler: Any?
)

class ControllerSession(
    controller: Any,
    val isDedicatedVideoTab: Boolean,
    var filterState: FilterState
) {
    val controllerRef = WeakReference(controller)
    var recyclerViewRef: WeakReference<View>? = null

    @Volatile
    var generation: Int = 0

    // Maps lastKeptMessageId -> real TDLib nextFromMessageId (-1L sentinel means end-of-history 0L)
    val cursorMap = ConcurrentHashMap<Long, Long>()

    @Volatile
    var lastAnchor: ReloadAnchor? = null

    // When MAX_PAGES is reached with 0 matches and more history remains, allow continuing deeper
    @Volatile
    var resumeFromMessageId: Long = 0L

    // One-shot starting offset override used when user triggers "继续扫描更早消息"
    @Volatile
    var resumeOffsetOverride: Long? = null

    @Volatile
    var isScanning: Boolean = false

    @Volatile
    var scannedPages: Int = 0

    @Volatile
    var scannedMessages: Int = 0

    @Volatile
    var matchedCount: Int = 0

    @Volatile
    var onStateUpdated: (() -> Unit)? = null

    fun notifyStateUpdated() {
        val cb = onStateUpdated ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            cb()
        } else {
            ControllerBridge.mainHandler.post(cb)
        }
    }
}

object ControllerBridge {
    const val MEDIA_RECYCLER_VIEW_CLASS = "org.thunderdog.challegram.v.MediaRecyclerView"
    const val END_OF_HISTORY_SENTINEL = -1L

    val mainHandler = Handler(Looper.getMainLooper())

    private val sessionsByController = WeakHashMap<Any, ControllerSession>()
    private val dataFieldByClass = ConcurrentHashMap<Class<*>, Field>()

    @Volatile
    private var mediaRecyclerViewClass: Class<*>? = null

    fun getMediaRecyclerViewClass(cl: ClassLoader): Class<*>? {
        mediaRecyclerViewClass?.let { return it }
        return try {
            Class.forName(MEDIA_RECYCLER_VIEW_CLASS, false, cl).also {
                mediaRecyclerViewClass = it
            }
        } catch (t: Throwable) {
            XposedBridge.log("${TdApiCompat.TAG} MediaRecyclerView class not found: ${t.message}")
            null
        }
    }

    @Synchronized
    fun getOrCreateSession(
        controller: Any,
        contextForPrefs: android.content.Context? = null
    ): ControllerSession? {
        sessionsByController[controller]?.let { return it }
        val filterFieldVal = readSearchFilterField(controller)
        if (!TdApiCompat.isMediaSupportedFilter(filterFieldVal)) {
            return null
        }
        val isDedicatedVideo = TdApiCompat.isDedicatedVideoFilter(filterFieldVal)
        val initialFilter = if (contextForPrefs != null) {
            FilterPrefs.loadInitialFilter(contextForPrefs, isDedicatedVideo)
        } else {
            FilterState(
                mediaType = if (isDedicatedVideo) MediaType.VIDEO_ONLY else MediaType.ALL,
                minVideoDurationSec = 0
            )
        }
        val session = ControllerSession(controller, isDedicatedVideo, initialFilter)
        sessionsByController[controller] = session
        return session
    }

    @Synchronized
    fun getSession(controller: Any): ControllerSession? {
        return sessionsByController[controller]
    }

    /**
     * Resolves SharedMediaController from Client.send's ResultHandler lambda/anonymous class.
     * In SharedBaseController.performRequest: `tdlib.client().send(function, object -> processData(...))`
     * The lambda captures `this` (the SharedMediaController).
     */
    fun resolveControllerFromHandler(handler: Any?, cl: ClassLoader): Any? {
        if (handler == null) return null
        val rvClass = getMediaRecyclerViewClass(cl) ?: return null
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>()
        queue.add(handler to 0)
        visited.add(handler)

        while (queue.isNotEmpty()) {
            val (obj, depth) = queue.removeFirst()
            if (depth > 0 && looksLikeMediaController(obj, rvClass)) {
                return obj
            }
            if (depth >= 2) continue
            for (field in getAllDeclaredFields(obj.javaClass)) {
                val type = field.type
                if (type.isPrimitive || type == String::class.java || type.name.startsWith("java.")) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue
                if (!visited.contains(value)) {
                    visited.add(value)
                    queue.add(value to (depth + 1))
                }
            }
        }
        return null
    }

    /**
     * Resolves SharedMediaController from a MediaRecyclerView instance by inspecting its attached
     * adapter, scroll listeners, and measureCallback for a back-reference to the outer controller
     * whose MediaRecyclerView field === this MediaRecyclerView.
     */
    fun resolveControllerFromRecyclerView(rv: View, cl: ClassLoader): Any? {
        val rvClass = getMediaRecyclerViewClass(cl) ?: return null
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val queue = ArrayDeque<Pair<Any, Int>>()
        queue.add(rv to 0)
        visited.add(rv)

        while (queue.isNotEmpty()) {
            val (obj, depth) = queue.removeFirst()
            if (depth > 0 && hasFieldPointingToExact(obj, rv) && looksLikeMediaController(obj, rvClass)) {
                return obj
            }
            if (depth >= 3) continue
            for (field in getAllDeclaredFields(obj.javaClass)) {
                if (Modifier.isStatic(field.modifiers)) continue
                val type = field.type
                if (type.isPrimitive || type == String::class.java || type == Class::class.java) continue
                // Skip Android View parent/context links to avoid walking out of RecyclerView subtree
                if (type == android.content.Context::class.java ||
                    type == android.view.ViewParent::class.java ||
                    type == View::class.java
                ) continue

                val value = runCatching {
                    field.isAccessible = true
                    field.get(obj)
                }.getOrNull() ?: continue

                when (value) {
                    is Collection<*> -> {
                        for (item in value) {
                            if (item != null && !visited.contains(item)) {
                                visited.add(item)
                                queue.add(item to (depth + 1))
                            }
                        }
                    }
                    is Array<*> -> {
                        for (item in value) {
                            if (item != null && !visited.contains(item)) {
                                visited.add(item)
                                queue.add(item to (depth + 1))
                            }
                        }
                    }
                    else -> {
                        if (!visited.contains(value)) {
                            visited.add(value)
                            queue.add(value to (depth + 1))
                        }
                    }
                }
            }
        }
        return null
    }

    private fun looksLikeMediaController(obj: Any, rvClass: Class<*>): Boolean {
        val fields = getAllDeclaredFields(obj.javaClass)
        val hasRvField = fields.any { rvClass.isAssignableFrom(it.type) }
        if (!hasRvField) return false
        val hasFilterField = fields.any { TdApiCompat.searchMessagesFilterClass.isAssignableFrom(it.type) }
        return hasFilterField
    }

    private fun hasFieldPointingToExact(obj: Any, target: Any): Boolean {
        for (field in getAllDeclaredFields(obj.javaClass)) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.type.isPrimitive) continue
            val valObj = runCatching {
                field.isAccessible = true
                field.get(obj)
            }.getOrNull()
            if (valObj === target) return true
        }
        return false
    }

    private fun readSearchFilterField(controller: Any): Any? {
        for (field in getAllDeclaredFields(controller.javaClass)) {
            if (TdApiCompat.searchMessagesFilterClass.isAssignableFrom(field.type)) {
                val value = runCatching {
                    field.isAccessible = true
                    field.get(controller)
                }.getOrNull()
                if (value != null) return value
            }
        }
        return null
    }

    fun extractContextFromController(controller: Any): android.content.Context? {
        val rvClass = mediaRecyclerViewClass ?: return null
        for (field in getAllDeclaredFields(controller.javaClass)) {
            if (rvClass.isAssignableFrom(field.type)) {
                val rv = runCatching {
                    field.isAccessible = true
                    field.get(controller) as? View
                }.getOrNull()
                if (rv != null) return rv.context?.applicationContext
            }
        }
        return null
    }

    fun hasKnownDataField(controller: Any): Boolean {
        return dataFieldByClass.containsKey(controller.javaClass)
    }

    fun snapshotNullArrayListFields(controller: Any): List<Field> {
        if (dataFieldByClass.containsKey(controller.javaClass)) return emptyList()
        val result = ArrayList<Field>()
        for (field in getAllDeclaredFields(controller.javaClass)) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (List::class.java.isAssignableFrom(field.type)) {
                val value = runCatching {
                    field.isAccessible = true
                    field.get(controller)
                }.getOrNull()
                if (value == null) {
                    result.add(field)
                }
            }
        }
        return result
    }

    fun detectDataFieldAfterUiPost(controller: Any, previouslyNull: List<Field>) {
        if (previouslyNull.isEmpty() || dataFieldByClass.containsKey(controller.javaClass)) return

        fun check(attempt: Int) {
            if (dataFieldByClass.containsKey(controller.javaClass)) return
            for (field in previouslyNull) {
                val value = runCatching {
                    field.isAccessible = true
                    field.get(controller)
                }.getOrNull()
                if (value is List<*>) {
                    dataFieldByClass[controller.javaClass] = field
                    XposedBridge.log(
                        "${TdApiCompat.TAG} Detected dataField=${field.declaringClass.simpleName}.${field.name} " +
                            "size=${value.size} on ${controller.javaClass.simpleName}"
                    )
                    return
                }
            }
            if (attempt < 10) {
                mainHandler.postDelayed({ check(attempt + 1) }, 60L)
            }
        }
        mainHandler.post { check(0) }
    }

    private fun resolveDataFieldFallback(controller: Any): Field? {
        dataFieldByClass[controller.javaClass]?.let { return it }
        for (field in getAllDeclaredFields(controller.javaClass)) {
            if (Modifier.isStatic(field.modifiers) || !List::class.java.isAssignableFrom(field.type)) continue
            val list = runCatching {
                field.isAccessible = true
                field.get(controller) as? List<*>
            }.getOrNull() ?: continue
            val first = list.firstOrNull() ?: continue
            val holdsTdApi = getAllDeclaredFields(first.javaClass).any { f ->
                f.type.name.startsWith("org.drinkless.tdlib.TdApi$")
            }
            if (holdsTdApi) {
                dataFieldByClass[controller.javaClass] = field
                XposedBridge.log(
                    "${TdApiCompat.TAG} Fallback dataField=${field.declaringClass.simpleName}.${field.name} " +
                        "elem=${first.javaClass.simpleName}"
                )
                return field
            }
        }
        return null
    }

    fun triggerReload(session: ControllerSession, continueDeepScan: Boolean = false): Boolean {
        val controller = session.controllerRef.get()
        val anchor = session.lastAnchor
        val ctrlId = controller?.let { System.identityHashCode(it) } ?: 0
        if (controller == null || anchor == null) {
            XposedBridge.log("${TdApiCompat.TAG} triggerReload aborted ctrl=$ctrlId hasCtrl=${controller != null} hasAnchor=${anchor != null}")
            return false
        }

        fun runOnMain() {
            session.generation++
            session.cursorMap.clear()
            if (continueDeepScan && session.resumeFromMessageId != 0L) {
                session.resumeOffsetOverride = session.resumeFromMessageId
                session.resumeFromMessageId = 0L
            } else {
                session.resumeOffsetOverride = null
                session.resumeFromMessageId = 0L
            }
            session.scannedPages = 0
            session.scannedMessages = 0
            session.matchedCount = 0

            // Reset `SharedBaseController.data = null` on main thread so:
            // 1) getCurrentOffset(0) returns 0L (matching anchor's offset=0 in processData)
            // 2) target == null inside addItems() forces buildCells() even when 0 items match
            val dataField = resolveDataFieldFallback(controller)
            var prevSize = -1
            if (dataField != null) {
                runCatching {
                    dataField.isAccessible = true
                    prevSize = (dataField.get(controller) as? List<*>)?.size ?: -1
                    dataField.set(controller, null)
                }.onFailure {
                    XposedBridge.log("${TdApiCompat.TAG} clear dataField error: ${it.message}")
                }
            }
            XposedBridge.log(
                "${TdApiCompat.TAG} triggerReload ctrl=$ctrlId gen=${session.generation} " +
                    "dataField=${dataField?.name ?: "null"} prevSize=$prevSize " +
                    "state=${session.filterState} continue=$continueDeepScan"
            )
            TdlibFilterHook.sendAnchorReload(session, anchor)
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain()
        } else {
            mainHandler.post { runOnMain() }
        }
        return true
    }

    fun getAllDeclaredFields(clazz: Class<*>): List<Field> {
        val fields = ArrayList<Field>()
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            fields.addAll(cur.declaredFields)
            cur = cur.superclass
        }
        return fields
    }
}
