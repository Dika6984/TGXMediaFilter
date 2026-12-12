package com.tgx.mediafilter

import de.robv.android.xposed.XposedBridge
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy

object TdApiCompat {
    const val TAG = "[TGXMediaFilter]"

    @Volatile
    private var initialized = false

    lateinit var clientClass: Class<*>
        private set
    lateinit var functionClass: Class<*>
        private set
    lateinit var objectClass: Class<*>
        private set
    lateinit var searchChatMessagesClass: Class<*>
        private set
    lateinit var searchMessagesFilterClass: Class<*>
        private set
    lateinit var filterPhotoClass: Class<*>
        private set
    lateinit var filterVideoClass: Class<*>
        private set
    lateinit var filterPhotoAndVideoClass: Class<*>
        private set
    lateinit var foundChatMessagesClass: Class<*>
        private set
    lateinit var messagesClass: Class<*>
        private set
    lateinit var messageClass: Class<*>
        private set
    lateinit var messagePhotoClass: Class<*>
        private set
    lateinit var messageVideoClass: Class<*>
        private set
    lateinit var videoClass: Class<*>
        private set
    lateinit var errorClass: Class<*>
        private set

    private lateinit var scmAllFields: List<Field>
    private lateinit var scmChatIdField: Field
    private lateinit var scmQueryField: Field
    private lateinit var scmFromMessageIdField: Field
    private lateinit var scmOffsetField: Field
    private lateinit var scmLimitField: Field
    private lateinit var scmFilterField: Field

    private lateinit var fcmMessagesField: Field
    private lateinit var fcmNextFromMessageIdField: Field
    private lateinit var fcmTotalCountField: Field

    private lateinit var msgsMessagesField: Field
    private lateinit var msgsTotalCountField: Field

    private lateinit var msgIdField: Field
    private lateinit var msgContentField: Field
    private lateinit var msgVideoField: Field
    private lateinit var videoDurationField: Field

    @Synchronized
    fun ensureInit(cl: ClassLoader): Boolean {
        if (initialized) return true
        return try {
            clientClass = Class.forName("org.drinkless.tdlib.Client", false, cl)
            functionClass = Class.forName("org.drinkless.tdlib.TdApi\$Function", false, cl)
            objectClass = Class.forName("org.drinkless.tdlib.TdApi\$Object", false, cl)
            searchChatMessagesClass = Class.forName("org.drinkless.tdlib.TdApi\$SearchChatMessages", false, cl)
            searchMessagesFilterClass = Class.forName("org.drinkless.tdlib.TdApi\$SearchMessagesFilter", false, cl)
            filterPhotoClass = Class.forName("org.drinkless.tdlib.TdApi\$SearchMessagesFilterPhoto", false, cl)
            filterVideoClass = Class.forName("org.drinkless.tdlib.TdApi\$SearchMessagesFilterVideo", false, cl)
            filterPhotoAndVideoClass = Class.forName("org.drinkless.tdlib.TdApi\$SearchMessagesFilterPhotoAndVideo", false, cl)
            foundChatMessagesClass = Class.forName("org.drinkless.tdlib.TdApi\$FoundChatMessages", false, cl)
            messagesClass = Class.forName("org.drinkless.tdlib.TdApi\$Messages", false, cl)
            messageClass = Class.forName("org.drinkless.tdlib.TdApi\$Message", false, cl)
            messagePhotoClass = Class.forName("org.drinkless.tdlib.TdApi\$MessagePhoto", false, cl)
            messageVideoClass = Class.forName("org.drinkless.tdlib.TdApi\$MessageVideo", false, cl)
            videoClass = Class.forName("org.drinkless.tdlib.TdApi\$Video", false, cl)
            errorClass = Class.forName("org.drinkless.tdlib.TdApi\$Error", false, cl)

            scmAllFields = searchChatMessagesClass.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }

            scmChatIdField = getField(searchChatMessagesClass, "chatId")
            scmQueryField = getField(searchChatMessagesClass, "query")
            scmFromMessageIdField = getField(searchChatMessagesClass, "fromMessageId")
            scmOffsetField = getField(searchChatMessagesClass, "offset")
            scmLimitField = getField(searchChatMessagesClass, "limit")
            scmFilterField = getField(searchChatMessagesClass, "filter")

            fcmMessagesField = getField(foundChatMessagesClass, "messages")
            fcmNextFromMessageIdField = getField(foundChatMessagesClass, "nextFromMessageId")
            fcmTotalCountField = getField(foundChatMessagesClass, "totalCount")

            msgsMessagesField = getField(messagesClass, "messages")
            msgsTotalCountField = getField(messagesClass, "totalCount")

            msgIdField = getField(messageClass, "id")
            msgContentField = getField(messageClass, "content")
            msgVideoField = getField(messageVideoClass, "video")
            videoDurationField = getField(videoClass, "duration")

            initialized = true
            true
        } catch (t: Throwable) {
            XposedBridge.log("$TAG TdApiCompat init failed: ${t.message}")
            XposedBridge.log(t)
            false
        }
    }

    private fun getField(clazz: Class<*>, name: String): Field {
        return clazz.getDeclaredField(name).apply { isAccessible = true }
    }

    fun findClientSendMethods(): List<Method> {
        return clientClass.declaredMethods.filter { method ->
            val params = method.parameterTypes
            params.size >= 2 &&
                params[0] == functionClass &&
                isResultHandlerInterface(params[1])
        }
    }

    private fun isResultHandlerInterface(clazz: Class<*>): Boolean {
        if (!clazz.isInterface) return false
        val abstractMethods = clazz.methods.filter { Modifier.isAbstract(it.modifiers) }
        return abstractMethods.size == 1 &&
            abstractMethods[0].parameterTypes.size == 1 &&
            abstractMethods[0].parameterTypes[0] == objectClass
    }

    fun createFilterObject(mediaType: MediaType): Any {
        return when (mediaType) {
            MediaType.PHOTO_ONLY -> filterPhotoClass.getDeclaredConstructor().newInstance()
            MediaType.VIDEO_ONLY -> filterVideoClass.getDeclaredConstructor().newInstance()
            MediaType.ALL -> filterPhotoAndVideoClass.getDeclaredConstructor().newInstance()
        }
    }

    fun isMediaSupportedFilter(filter: Any?): Boolean {
        if (filter == null) return false
        return filterPhotoAndVideoClass.isInstance(filter) ||
            filterVideoClass.isInstance(filter)
    }

    fun isDedicatedVideoFilter(filter: Any?): Boolean {
        return filter != null && filterVideoClass.isInstance(filter)
    }

    fun isSearchChatMessages(obj: Any?): Boolean {
        return obj != null && searchChatMessagesClass.isInstance(obj)
    }

    data class SearchQueryInfo(
        val chatId: Long,
        val query: String?,
        val fromMessageId: Long,
        val offset: Int,
        val limit: Int,
        val filter: Any?
    )

    fun readSearchQuery(scm: Any): SearchQueryInfo {
        return SearchQueryInfo(
            chatId = scmChatIdField.getLong(scm),
            query = scmQueryField.get(scm) as? String,
            fromMessageId = scmFromMessageIdField.getLong(scm),
            offset = scmOffsetField.getInt(scm),
            limit = scmLimitField.getInt(scm),
            filter = scmFilterField.get(scm)
        )
    }

    fun cloneSearchChatMessages(
        orig: Any,
        newFromMessageId: Long? = null,
        newLimit: Int? = null,
        newFilter: Any? = null
    ): Any {
        val ctor = searchChatMessagesClass.getDeclaredConstructor().apply { isAccessible = true }
        val copy = ctor.newInstance()
        for (f in scmAllFields) {
            f.set(copy, f.get(orig))
        }
        if (newFromMessageId != null) {
            scmFromMessageIdField.setLong(copy, newFromMessageId)
        }
        if (newLimit != null) {
            scmLimitField.setInt(copy, newLimit)
        }
        if (newFilter != null) {
            scmFilterField.set(copy, newFilter)
        }
        return copy
    }

    fun isFoundChatMessages(obj: Any?): Boolean = obj != null && foundChatMessagesClass.isInstance(obj)
    fun isMessages(obj: Any?): Boolean = obj != null && messagesClass.isInstance(obj)
    fun isError(obj: Any?): Boolean = obj != null && errorClass.isInstance(obj)

    data class MessagesPage(
        val messages: List<Any>,
        val nextFromMessageId: Long,
        val totalCount: Int,
        val isFoundChatMessages: Boolean
    )

    fun extractMessagesPage(obj: Any): MessagesPage? {
        return when {
            isFoundChatMessages(obj) -> {
                @Suppress("UNCHECKED_CAST")
                val arr = fcmMessagesField.get(obj) as? Array<Any?> ?: emptyArray()
                val nextId = fcmNextFromMessageIdField.getLong(obj)
                val total = fcmTotalCountField.getInt(obj)
                MessagesPage(arr.filterNotNull(), nextId, total, isFoundChatMessages = true)
            }
            isMessages(obj) -> {
                @Suppress("UNCHECKED_CAST")
                val arr = msgsMessagesField.get(obj) as? Array<Any?> ?: emptyArray()
                val list = arr.filterNotNull()
                val nextId = list.lastOrNull()?.let { getMessageId(it) } ?: 0L
                val total = msgsTotalCountField.getInt(obj)
                MessagesPage(list, nextId, total, isFoundChatMessages = false)
            }
            else -> null
        }
    }

    fun buildMessagesResult(
        messages: List<Any>,
        nextFromMessageId: Long,
        totalCount: Int,
        asFoundChatMessages: Boolean
    ): Any {
        val typedArray = ReflectArray.newInstance(messageClass, messages.size)
        for (i in messages.indices) {
            ReflectArray.set(typedArray, i, messages[i])
        }
        return if (asFoundChatMessages) {
            val res = foundChatMessagesClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            fcmTotalCountField.setInt(res, totalCount)
            fcmMessagesField.set(res, typedArray)
            fcmNextFromMessageIdField.setLong(res, nextFromMessageId)
            res
        } else {
            val res = messagesClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            msgsTotalCountField.setInt(res, totalCount)
            msgsMessagesField.set(res, typedArray)
            res
        }
    }

    fun getMessageId(message: Any): Long {
        return msgIdField.getLong(message)
    }

    fun getVideoDurationOrNull(message: Any): Int? {
        val content = msgContentField.get(message) ?: return null
        if (!messageVideoClass.isInstance(content)) return null
        val video = msgVideoField.get(content) ?: return null
        return videoDurationField.getInt(video)
    }

    fun matchesFilter(message: Any, state: FilterState, isDedicatedVideoTab: Boolean): Boolean {
        val content = msgContentField.get(message) ?: return false
        val effectiveType = state.effectiveMediaType(isDedicatedVideoTab)
        return when {
            messagePhotoClass.isInstance(content) -> {
                effectiveType != MediaType.VIDEO_ONLY
            }
            messageVideoClass.isInstance(content) -> {
                if (effectiveType == MediaType.PHOTO_ONLY) {
                    false
                } else if (state.minVideoDurationSec > 0) {
                    val video = msgVideoField.get(content) ?: return false
                    val duration = videoDurationField.getInt(video)
                    duration >= state.minVideoDurationSec
                } else {
                    true
                }
            }
            else -> false
        }
    }

    fun wrapResultHandler(handlerInterface: Class<*>, onResult: (Any?) -> Unit): Any {
        val methodName = handlerInterface.methods.first { Modifier.isAbstract(it.modifiers) }.name
        return Proxy.newProxyInstance(
            handlerInterface.classLoader,
            arrayOf(handlerInterface)
        ) { proxy, method, args ->
            if (method.name == methodName) {
                val obj = args?.firstOrNull()
                try {
                    onResult(obj)
                } catch (t: Throwable) {
                    XposedBridge.log("$TAG ResultHandler callback error: ${t.message}")
                    XposedBridge.log(t)
                }
                null
            } else {
                when (method.name) {
                    "toString" -> "TGXMediaFilterResultHandlerProxy"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
        }
    }

    fun invokeResultHandler(handler: Any, resultObj: Any?) {
        val clazz = handler.javaClass
        val candidates = clazz.methods.asSequence() +
            clazz.declaredMethods.asSequence() +
            clazz.interfaces.asSequence().flatMap { it.methods.asSequence() }
        val method = candidates.firstOrNull { m ->
            m.parameterTypes.size == 1 && m.parameterTypes[0] == objectClass
        } ?: run {
            XposedBridge.log("$TAG invokeResultHandler: no matching method on ${clazz.name}")
            return
        }
        method.isAccessible = true
        method.invoke(handler, resultObj)
    }
}
