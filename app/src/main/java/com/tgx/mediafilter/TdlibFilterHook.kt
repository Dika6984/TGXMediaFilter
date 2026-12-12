package com.tgx.mediafilter

import android.content.Context
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Method

object TdlibFilterHook {
    private const val MAX_PAGES_PER_BATCH = 30
    private const val TARGET_MIN_BATCH = 18
    private const val TARGET_MAX_BATCH = 36
    private const val SCAN_PAGE_LIMIT = 100

    // Prevents double-interception when Client.send(2-arg) delegates to Client.send(3-arg)
    private val hookDepth = ThreadLocal.withInitial { 0 }

    // Marks calls dispatched by our own module so hooks pass them straight through
    private val internalSend = ThreadLocal.withInitial { false }

    @Volatile
    var appContextProvider: (() -> Context?)? = null

    fun install(cl: ClassLoader) {
        if (!TdApiCompat.ensureInit(cl)) return
        val sendMethods = TdApiCompat.findClientSendMethods()
        if (sendMethods.isEmpty()) {
            XposedBridge.log("${TdApiCompat.TAG} No Client.send methods found")
            return
        }

        for (method in sendMethods) {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val depth = hookDepth.get() ?: 0
                    hookDepth.set(depth + 1)

                    if (depth > 0 || internalSend.get() == true) return

                    try {
                        handleClientSend(param, method, cl)
                    } catch (t: Throwable) {
                        XposedBridge.log("${TdApiCompat.TAG} handleClientSend error: ${t.message}")
                        XposedBridge.log(t)
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val depth = hookDepth.get() ?: 1
                    hookDepth.set((depth - 1).coerceAtLeast(0))
                }
            })
        }
        XposedBridge.log("${TdApiCompat.TAG} Hooked ${sendMethods.size} Client.send method(s)")
    }

    private fun handleClientSend(param: XC_MethodHook.MethodHookParam, sendMethod: Method, cl: ClassLoader) {
        val queryObj = param.args.getOrNull(0) ?: return
        if (!TdApiCompat.isSearchChatMessages(queryObj)) return

        val info = TdApiCompat.readSearchQuery(queryObj)
        // Only intercept media gallery queries (non-text search) with supported filter
        if (!info.query.isNullOrEmpty()) return
        if (!TdApiCompat.isMediaSupportedFilter(info.filter)) return

        val origHandler = param.args.getOrNull(1) ?: return
        val origExceptionHandler = if (param.args.size >= 3) param.args[2] else null

        val controller = ControllerBridge.resolveControllerFromHandler(origHandler, cl)
        if (controller == null) {
            XposedBridge.log(
                "${TdApiCompat.TAG} SearchChatMessages ctrl=null handler=${origHandler.javaClass.name} " +
                    "chat=${info.chatId} from=${info.fromMessageId} filter=${info.filter?.javaClass?.simpleName}"
            )
            return
        }
        val ctx = appContextProvider?.invoke() ?: ControllerBridge.extractContextFromController(controller)
        val session = ControllerBridge.getOrCreateSession(controller, ctx)
        if (session == null) {
            XposedBridge.log("${TdApiCompat.TAG} SearchChatMessages session=null ctrl=${controller.javaClass.name}")
            return
        }

        // Save initial (offset == 0) request as reload anchor
        if (info.fromMessageId == 0L) {
            session.lastAnchor = ReloadAnchor(
                client = param.thisObject,
                sendMethod = sendMethod,
                originalQuery = TdApiCompat.cloneSearchChatMessages(queryObj),
                originalHandler = origHandler,
                originalExceptionHandler = origExceptionHandler
            )
            // If user changed filter before initial request or reloaded from scratch
            val overrideOffset = session.resumeOffsetOverride
            if (overrideOffset == null) {
                session.cursorMap.clear()
                session.resumeFromMessageId = 0L
            }
        }

        val state = session.filterState
        val isDedicatedVideo = session.isDedicatedVideoTab
        val effectiveType = state.effectiveMediaType(isDedicatedVideo)
        val needsServerFilterRewrite = !isDedicatedVideo && effectiveType != MediaType.ALL
        val needsDurationFilter = state.needsClientDurationFilter(isDedicatedVideo)

        XposedBridge.log(
            "${TdApiCompat.TAG} SearchChatMessages ctrl=${System.identityHashCode(controller)} " +
                "chat=${info.chatId} from=${info.fromMessageId} limit=${info.limit} " +
                "origFilter=${info.filter?.javaClass?.simpleName} state=$state dedVideo=$isDedicatedVideo"
        )

        // Fast path: default "All media" without duration threshold -> pass through,
        // while passively capturing dataField on initial load if not yet known
        if (!needsServerFilterRewrite && !needsDurationFilter) {
            if (info.fromMessageId == 0L && !ControllerBridge.hasKnownDataField(controller)) {
                val handlerInterface = sendMethod.parameterTypes[1]
                param.args[1] = TdApiCompat.wrapResultHandler(handlerInterface) { resultObj ->
                    deliverResultWithDataFieldDetection(controller, origHandler, resultObj)
                }
            }
            return
        }

        // Handle one-shot cursor continuation or cursorMap remapping for loadMore
        val actualStartOffset: Long = if (info.fromMessageId == 0L) {
            val override = session.resumeOffsetOverride
            if (override != null) {
                session.resumeOffsetOverride = null
                override
            } else {
                0L
            }
        } else {
            val mapped = session.cursorMap.remove(info.fromMessageId)
            if (mapped == ControllerBridge.END_OF_HISTORY_SENTINEL) {
                // Already reached end of chat history during previous batch scan
                param.result = null
                val emptyResult = TdApiCompat.buildMessagesResult(emptyList(), 0L, 0, asFoundChatMessages = true)
                TdApiCompat.invokeResultHandler(origHandler, emptyResult)
                return
            }
            mapped ?: info.fromMessageId
        }

        // Intercept normal dispatch and run our filtered query / multi-page scan
        param.result = null

        if (!needsDurationFilter) {
            // Only server-side media type filter (Photo only or Video only) -> single TDLib request
            val newFilter = TdApiCompat.createFilterObject(effectiveType)
            val rewrittenQuery = TdApiCompat.cloneSearchChatMessages(
                queryObj,
                newFromMessageId = actualStartOffset,
                newFilter = newFilter
            )
            val gen = session.generation
            val handlerInterface = sendMethod.parameterTypes[1]
            val proxyHandler = TdApiCompat.wrapResultHandler(handlerInterface) { resultObj ->
                if (gen != session.generation) return@wrapResultHandler
                deliverResultWithDataFieldDetection(controller, origHandler, resultObj)
            }
            sendRaw(param.thisObject, sendMethod, rewrittenQuery, proxyHandler, origExceptionHandler)
        } else {
            // Client-side duration filtering with cursor-remapped multi-page pagination
            startFilteredScan(
                session = session,
                controller = controller,
                client = param.thisObject,
                sendMethod = sendMethod,
                baseQuery = queryObj,
                origHandler = origHandler,
                origExceptionHandler = origExceptionHandler,
                effectiveType = effectiveType,
                startOffset = actualStartOffset,
                origLimit = info.limit
            )
        }
    }

    fun sendAnchorReload(session: ControllerSession, anchor: ReloadAnchor) {
        try {
            val state = session.filterState
            val isDedicatedVideo = session.isDedicatedVideoTab
            val effectiveType = state.effectiveMediaType(isDedicatedVideo)
            val needsDurationFilter = state.needsClientDurationFilter(isDedicatedVideo)

            val startOffset = session.resumeOffsetOverride ?: 0L
            session.resumeOffsetOverride = null

            val controller = session.controllerRef.get() ?: return
            val newFilter = if (isDedicatedVideo) null else TdApiCompat.createFilterObject(effectiveType)

            XposedBridge.log(
                "${TdApiCompat.TAG} sendAnchorReload ctrl=${System.identityHashCode(controller)} " +
                    "effectiveType=$effectiveType minDur=${state.minVideoDurationSec} " +
                    "startOffset=$startOffset needsDur=$needsDurationFilter"
            )

            if (!needsDurationFilter) {
                val rewritten = TdApiCompat.cloneSearchChatMessages(
                    anchor.originalQuery,
                    newFromMessageId = startOffset,
                    newFilter = newFilter
                )
                val gen = session.generation
                val handlerInterface = anchor.sendMethod.parameterTypes[1]
                val proxyHandler = TdApiCompat.wrapResultHandler(handlerInterface) { resultObj ->
                    if (gen != session.generation) return@wrapResultHandler
                    deliverResultWithDataFieldDetection(controller, anchor.originalHandler, resultObj)
                }
                sendRaw(anchor.client, anchor.sendMethod, rewritten, proxyHandler, anchor.originalExceptionHandler)
            } else {
                val info = TdApiCompat.readSearchQuery(anchor.originalQuery)
                startFilteredScan(
                    session = session,
                    controller = controller,
                    client = anchor.client,
                    sendMethod = anchor.sendMethod,
                    baseQuery = anchor.originalQuery,
                    origHandler = anchor.originalHandler,
                    origExceptionHandler = anchor.originalExceptionHandler,
                    effectiveType = effectiveType,
                    startOffset = startOffset,
                    origLimit = info.limit
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("${TdApiCompat.TAG} sendAnchorReload error: ${t.message}")
            XposedBridge.log(t)
        }
    }

    private fun startFilteredScan(
        session: ControllerSession,
        controller: Any,
        client: Any,
        sendMethod: Method,
        baseQuery: Any,
        origHandler: Any,
        origExceptionHandler: Any?,
        effectiveType: MediaType,
        startOffset: Long,
        origLimit: Int
    ) {
        val generation = session.generation
        val state = session.filterState
        val isDedicatedVideo = session.isDedicatedVideoTab
        val targetBatchSize = origLimit.coerceIn(TARGET_MIN_BATCH, TARGET_MAX_BATCH)
        val perPageLimit = maxOf(origLimit, 60).coerceAtMost(SCAN_PAGE_LIMIT)
        val rewrittenFilter = if (isDedicatedVideo) null else TdApiCompat.createFilterObject(effectiveType)

        val collected = ArrayList<Any>(targetBatchSize)
        val sampleDurations = ArrayList<Int>(5)
        val handlerInterface = sendMethod.parameterTypes[1]

        session.isScanning = true
        session.scannedPages = 0
        session.scannedMessages = 0
        session.matchedCount = 0
        session.notifyStateUpdated()

        fun fetchNextPage(currentOffset: Long, pagesFetched: Int, lastTotalCount: Int, sawFoundChatMessages: Boolean) {
            if (generation != session.generation) {
                session.isScanning = false
                session.notifyStateUpdated()
                return
            }

            val pageQuery = TdApiCompat.cloneSearchChatMessages(
                baseQuery,
                newFromMessageId = currentOffset,
                newLimit = perPageLimit,
                newFilter = rewrittenFilter
            )

            val pageHandler = TdApiCompat.wrapResultHandler(handlerInterface) { resultObj ->
                try {
                    if (generation != session.generation) {
                        session.isScanning = false
                        session.notifyStateUpdated()
                        return@wrapResultHandler
                    }

                    if (resultObj == null || TdApiCompat.isError(resultObj)) {
                        XposedBridge.log("${TdApiCompat.TAG} Scan error/null at page=$pagesFetched offset=$currentOffset obj=$resultObj")
                        session.isScanning = false
                        session.notifyStateUpdated()
                        if (collected.isNotEmpty()) {
                            val lastId = TdApiCompat.getMessageId(collected.last())
                            session.cursorMap[lastId] = currentOffset
                            val partial = TdApiCompat.buildMessagesResult(collected, currentOffset, lastTotalCount, sawFoundChatMessages)
                            deliverResultWithDataFieldDetection(controller, origHandler, partial)
                        } else {
                            deliverResultWithDataFieldDetection(controller, origHandler, resultObj)
                        }
                        return@wrapResultHandler
                    }

                    val page = TdApiCompat.extractMessagesPage(resultObj)
                    if (page == null) {
                        XposedBridge.log("${TdApiCompat.TAG} Scan unexpected object=${resultObj.javaClass.simpleName}")
                        session.isScanning = false
                        session.notifyStateUpdated()
                        deliverResultWithDataFieldDetection(controller, origHandler, resultObj)
                        return@wrapResultHandler
                    }

                    for (msg in page.messages) {
                        if (sampleDurations.size < 5) {
                            TdApiCompat.getVideoDurationOrNull(msg)?.let { sampleDurations.add(it) }
                        }
                        if (TdApiCompat.matchesFilter(msg, state, isDedicatedVideo)) {
                            collected.add(msg)
                        }
                    }

                    val newPages = pagesFetched + 1
                    session.scannedPages = newPages
                    session.scannedMessages += page.messages.size
                    session.matchedCount = collected.size
                    session.notifyStateUpdated()

                    val nextOffset = page.nextFromMessageId
                    // FoundChatMessages may legitimately return 0 messages with non-zero nextFromMessageId
                    // when local cache chunk has no matches; keep scanning while nextFromMessageId advances.
                    val reachedEnd = if (page.isFoundChatMessages) {
                        nextOffset == 0L || nextOffset == currentOffset
                    } else {
                        page.messages.isEmpty() || nextOffset == 0L || nextOffset == currentOffset
                    }
                    val enoughItems = collected.size >= targetBatchSize
                    val hitMaxPages = newPages >= MAX_PAGES_PER_BATCH

                    if (reachedEnd || enoughItems || hitMaxPages) {
                        session.isScanning = false
                        if (collected.isNotEmpty()) {
                            val lastKeptId = TdApiCompat.getMessageId(collected.last())
                            session.cursorMap[lastKeptId] = if (reachedEnd) {
                                ControllerBridge.END_OF_HISTORY_SENTINEL
                            } else {
                                nextOffset
                            }
                            session.resumeFromMessageId = 0L
                        } else {
                            session.resumeFromMessageId = if (reachedEnd) 0L else nextOffset
                        }
                        session.notifyStateUpdated()

                        XposedBridge.log(
                            "${TdApiCompat.TAG} Scan done ctrl=${System.identityHashCode(controller)} " +
                                "pages=$newPages scanned=${session.scannedMessages} matched=${collected.size} " +
                                "samples=$sampleDurations next=$nextOffset reachedEnd=$reachedEnd"
                        )

                        val finalNextOffset = if (reachedEnd) 0L else nextOffset
                        val synthesized = TdApiCompat.buildMessagesResult(
                            messages = collected,
                            nextFromMessageId = finalNextOffset,
                            totalCount = page.totalCount,
                            asFoundChatMessages = page.isFoundChatMessages
                        )
                        deliverResultWithDataFieldDetection(controller, origHandler, synthesized)
                    } else {
                        fetchNextPage(nextOffset, newPages, page.totalCount, page.isFoundChatMessages)
                    }
                } catch (t: Throwable) {
                    session.isScanning = false
                    session.notifyStateUpdated()
                    XposedBridge.log("${TdApiCompat.TAG} Scan callback exception: ${t.message}")
                    XposedBridge.log(t)
                }
            }

            sendRaw(client, sendMethod, pageQuery, pageHandler, origExceptionHandler)
        }

        fetchNextPage(startOffset, 0, 0, true)
    }

    private fun deliverResultWithDataFieldDetection(
        controller: Any,
        origHandler: Any,
        resultObj: Any?
    ) {
        try {
            val nullListFields = ControllerBridge.snapshotNullArrayListFields(controller)
            TdApiCompat.invokeResultHandler(origHandler, resultObj)
            if (nullListFields.isNotEmpty()) {
                ControllerBridge.detectDataFieldAfterUiPost(controller, nullListFields)
            }
        } catch (t: Throwable) {
            XposedBridge.log("${TdApiCompat.TAG} deliverResult error: ${t.message}")
            XposedBridge.log(t)
        }
    }

    private fun sendRaw(
        client: Any,
        sendMethod: Method,
        query: Any,
        handler: Any,
        exceptionHandler: Any?
    ) {
        internalSend.set(true)
        try {
            if (sendMethod.parameterTypes.size >= 3) {
                sendMethod.invoke(client, query, handler, exceptionHandler)
            } else {
                sendMethod.invoke(client, query, handler)
            }
        } finally {
            internalSend.set(false)
        }
    }
}
