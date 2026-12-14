package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.api.DeleteSimulatorParams
import com.portoperatingsystem.portos.api.DeleteSubscriptionParams
import com.portoperatingsystem.portos.api.GetMessageRequestParams
import com.portoperatingsystem.portos.api.GetSimulatorParams
import com.portoperatingsystem.portos.api.GetSubscriptionParams
import com.portoperatingsystem.portos.api.ListEndpointsParams
import com.portoperatingsystem.portos.api.PortosApi
import com.portoperatingsystem.portos.auth.Credentials
import com.portoperatingsystem.portos.auth.DPoP
import com.portoperatingsystem.portos.models.CapabilityRequestMessage
import com.portoperatingsystem.portos.models.CreateMessageRequest
import com.portoperatingsystem.portos.models.CreateMessageRequestResponseType
import com.portoperatingsystem.portos.models.CreateMessageTarget
import com.portoperatingsystem.portos.models.CreateMessageTargetType
import com.portoperatingsystem.portos.models.Endpoint
import com.portoperatingsystem.portos.models.EndpointQueryRequest
import com.portoperatingsystem.portos.models.EndpointQueryRequestExpandItem
import com.portoperatingsystem.portos.models.ListEndpointsExpandItem
import com.portoperatingsystem.portos.models.MessageRequest
import com.portoperatingsystem.portos.models.MessageRequestStatus
import com.portoperatingsystem.portos.models.PaginationRequestContext
import com.portoperatingsystem.portos.models.Query
import com.portoperatingsystem.portos.models.QueryComparator
import com.portoperatingsystem.portos.models.Simulator
import com.portoperatingsystem.portos.models.Subscription
import com.portoperatingsystem.portos.models.SubscriptionInput
import com.portoperatingsystem.portos.models.UpsertSimulatorRequest
import com.portoperatingsystem.portos.models.UpsertSubscriptionRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import okhttp3.OkHttpClient

/** Exact-match filters for [PortOS.Endpoints.query]; set keys are ANDed. */
public data class EndpointFilter(
    val id: String? = null,
    val name: String? = null,
    val type: String? = null,
    val ownerId: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val serialNumber: String? = null,
    val enablement: String? = null,
    /** Endpoints declaring this capability interface name, e.g. `power`. */
    val interfaces: String? = null,
    /** Members of this readable endpoint group. */
    val groupId: String? = null,
) {
    /** The [Query] expression for this filter. */
    public fun toQuery(): Query {
        val nodes = listOf(
            "enablement" to enablement, "groupId" to groupId, "id" to id, "interfaces" to interfaces,
            "manufacturer" to manufacturer, "model" to model, "name" to name, "ownerId" to ownerId,
            "serialNumber" to serialNumber, "type" to type,
        ).mapNotNull { (k, v) -> v?.let { Query(match = QueryComparator(key = k, value = it)) } }
        return when (nodes.size) {
            0 -> Query()
            1 -> nodes[0]
            else -> Query(and = nodes)
        }
    }
}

/** Statuses a message request can still leave; every other status (unknown ones included) is final. */
public fun MessageRequestStatus.isFinal(): Boolean = this != MessageRequestStatus.QUEUED && this != MessageRequestStatus.IN_PROGRESS

/** The parts of a resource id `port1/<principalType>/<principalId>/<collection>/<id>`. */
public data class ResourceIdParts(val namespace: String, val principalType: String, val principalId: String, val id: String)

/** Splits `port1/principals/abc/subscriptions/xyz` into the path parameters operations take. */
public fun parseResourceId(id: String, collection: String): ResourceIdParts {
    val p = id.split('/')
    require(p.size == 5 && p[3] == collection && p.none { it.isEmpty() }) { "not a $collection id: $id" }
    return ResourceIdParts(p[0], p[1], p[2], p[4])
}

/**
 * The Port OS client: the common tasks as one call each, and every operation under [api].
 *
 * ```kotlin
 * val portos = PortOS(Credentials.static(System.getenv("PORTOS_TOKEN")))
 * val lamp = portos.endpoints.query(EndpointFilter(name = "Floor lamp")).first()
 * val request = portos.control(lamp.id, Power.turnOff(), wait = true)
 * println(request.status) // SUCCEEDED, PARTIALLY_SUCCEEDED or FAILED
 * ```
 *
 * Every argument has a documented default; inject [okHttpClient] (interceptors, MockWebServer),
 * [clock], [retryPolicy], [throttle] and [observer] in tests, or replace the whole [transport].
 */
public class PortOS(
    credentials: Credentials? = null,
    baseUrl: String = DEFAULT_BASE_URL,
    okHttpClient: OkHttpClient = defaultOkHttpClient,
    retryPolicy: RetryPolicy = RetryPolicy(),
    /** Per-attempt timeout (connect + request + response). */
    timeout: Duration = 60.seconds,
    throttle: Throttle? = null,
    private val clock: Clock = SystemClock,
    observer: HttpObserver? = null,
    /** Sends DPoP proofs for `DPoP` tokens; share it with the [com.portoperatingsystem.portos.auth.OAuthClient] that got them. */
    dpop: DPoP? = null,
    /** Appended to the User-Agent, e.g. `my-app/1.2`. */
    userAgent: String? = null,
    defaultHeaders: Map<String, String> = emptyMap(),
    /** Replaces the HTTP transport entirely (the other transport settings are then unused). */
    transport: RequestExecutor? = null,
) {
    /** A client with a fixed bearer token. */
    public constructor(accessToken: String) : this(Credentials.static(accessToken))

    public val transport: RequestExecutor = transport ?: Transport(
        baseUrl = baseUrl,
        credentials = credentials,
        okHttpClient = okHttpClient,
        retryPolicy = retryPolicy,
        timeout = timeout,
        throttle = throttle,
        clock = clock,
        observer = observer,
        dpop = dpop,
        userAgentSuffix = userAgent,
        defaultHeaders = defaultHeaders,
    )

    /** Every API operation, grouped by tag: `portos.api.endpoints.listEndpoints(...)`. */
    public val api: PortosApi = PortosApi(this.transport)

    /** Find and read endpoints. */
    public val endpoints: Endpoints = Endpoints()

    /** Manage subscriptions. */
    public val subscriptions: Subscriptions = Subscriptions()

    /** Manage endpoint simulators (simulated devices). */
    public val simulators: Simulators = Simulators()

    public inner class Endpoints internal constructor() {
        /** Every endpoint the caller can see, all pages. */
        public fun list(params: ListEndpointsParams = ListEndpointsParams(), options: RequestOptions = RequestOptions()): Flow<Endpoint> =
            api.endpoints.listEndpointsAll(params, options)

        /** Every endpoint matching [filter], all pages collected. */
        public suspend fun query(filter: EndpointFilter, attributes: Boolean = false, pageSize: Int? = null, options: RequestOptions = RequestOptions()): List<Endpoint> =
            queryAll(filter.toQuery(), attributes, pageSize, options).toList()

        /** Endpoints matching a raw [Query] expression, page by page. */
        public fun queryAll(query: Query, attributes: Boolean = false, pageSize: Int? = null, options: RequestOptions = RequestOptions()): Flow<Endpoint> {
            val body = EndpointQueryRequest(
                query = query,
                expand = if (attributes) listOf(EndpointQueryRequestExpandItem.INTERFACES_ATTRIBUTES) else null,
                paginationContext = pageSize?.let { PaginationRequestContext(maxResults = it.toLong()) },
            )
            return flow {
                var page = body
                val seen = HashSet<String>()
                while (true) {
                    val res = api.endpoints.endpointQuery(page, options)
                    res.results.forEach { emit(it) }
                    val next = res.paginationContext?.nextToken
                    if (next.isNullOrEmpty() || !seen.add(next)) break
                    page = page.copy(paginationContext = (page.paginationContext ?: PaginationRequestContext()).copy(nextToken = next))
                }
            }
        }

        /** Endpoints matching [filter], page by page. */
        public fun queryAll(filter: EndpointFilter, attributes: Boolean = false, pageSize: Int? = null, options: RequestOptions = RequestOptions()): Flow<Endpoint> =
            queryAll(filter.toQuery(), attributes, pageSize, options)

        /**
         * One endpoint by id with its attribute states; null when not found. [fresh] asks the device for
         * current values (`forceDeviceAttributeQuery`); otherwise values may be absent.
         */
        public suspend fun get(id: String, fresh: Boolean = false, options: RequestOptions = RequestOptions()): Endpoint? =
            api.endpoints.listEndpoints(
                ListEndpointsParams(id = id, expand = listOf(ListEndpointsExpandItem.INTERFACES_ATTRIBUTES), forceDeviceAttributeQuery = if (fresh) true else null),
                options,
            ).results.firstOrNull()
    }

    public inner class Subscriptions internal constructor() {
        public fun list(options: RequestOptions = RequestOptions()): Flow<Subscription> = api.subscriptions.listSubscriptionsAll(options = options)

        public suspend fun get(id: String, options: RequestOptions = RequestOptions()): Subscription {
            val p = parseResourceId(id, "subscriptions")
            return api.subscriptions.getSubscription(GetSubscriptionParams(p.namespace, p.principalType, p.principalId, p.id), options)
        }

        public suspend fun create(subscription: SubscriptionInput, options: RequestOptions = RequestOptions()): Subscription =
            api.subscriptions.upsertSubscription(UpsertSubscriptionRequest(subscription), options = options)

        /** Deletes a subscription; reads its current ETag for If-Match unless [ifMatch] is given. */
        public suspend fun delete(id: String, ifMatch: String? = null, options: RequestOptions = RequestOptions()) {
            val p = parseResourceId(id, "subscriptions")
            val tag = ifMatch ?: withETag(options) { o ->
                api.subscriptions.getSubscription(GetSubscriptionParams(p.namespace, p.principalType, p.principalId, p.id), o)
            }.let { (cur, header) -> entityTag(header, cur.etag) }
            api.subscriptions.deleteSubscription(DeleteSubscriptionParams(p.namespace, p.principalType, p.principalId, p.id, ifMatch = tag), options)
        }
    }

    public inner class Simulators internal constructor() {
        public fun list(options: RequestOptions = RequestOptions()): Flow<Simulator> = api.endpointSimulators.listSimulatorsAll(options = options)

        public suspend fun get(id: String, options: RequestOptions = RequestOptions()): Simulator = api.endpointSimulators.getSimulator(GetSimulatorParams(id), options)

        public suspend fun create(body: UpsertSimulatorRequest, options: RequestOptions = RequestOptions()): Simulator =
            api.endpointSimulators.upsertSimulator(body, options = options)

        /** Deletes a simulator; reads its current ETag for If-Match unless [ifMatch] is given. */
        public suspend fun delete(id: String, ifMatch: String? = null, options: RequestOptions = RequestOptions()) {
            val tag = ifMatch ?: withETag(options) { o -> api.endpointSimulators.getSimulator(GetSimulatorParams(id), o) }
                .let { (cur, header) -> entityTag(header, cur.etag) }
            api.endpointSimulators.deleteSimulator(DeleteSimulatorParams(id, ifMatch = tag), options)
        }
    }

    /**
     * Sends a capability message (`Power.turnOff()`, `Brightness.setBrightness(...)`) to an endpoint as a
     * durable message request (POST /message-requests). The call carries an Idempotency-Key, so a retry
     * attaches to the same request and never resends the command. With [wait] it returns once the
     * request is final.
     */
    public suspend fun control(
        endpointId: String,
        message: CapabilityMessage<*>,
        responseType: CreateMessageRequestResponseType? = null,
        routeId: String? = null,
        targetType: CreateMessageTargetType = CreateMessageTargetType.ENDPOINT,
        wait: Boolean = false,
        options: RequestOptions = RequestOptions(),
    ): MessageRequest {
        val body = CreateMessageRequest(
            target = CreateMessageTarget(type = targetType, id = endpointId, routeId = routeId),
            message = CapabilityRequestMessage(message.toJson()),
            responseType = responseType,
        )
        val (created, etag) = withETag(options) { o -> api.messages.upsertMessageRequest(body, options = o) }
        if (!wait || created.status.isFinal()) return created
        return waitFor(created, etag, 30, options.copy(idempotencyKey = null))
    }

    /** Sends a capability message to [endpoint]; see the id overload. */
    public suspend fun control(
        endpoint: Endpoint,
        message: CapabilityMessage<*>,
        responseType: CreateMessageRequestResponseType? = null,
        routeId: String? = null,
        wait: Boolean = false,
        options: RequestOptions = RequestOptions(),
    ): MessageRequest = control(endpoint.id, message, responseType, routeId, wait = wait, options = options)

    /**
     * Waits until a message request is final (anything but QUEUED / IN_PROGRESS) with the server's ETag
     * long poll (`If-None-Match` + `Prefer: wait=<pollSeconds>`). The server's deadline bounds the
     * wait; cancel the coroutine to stop earlier.
     */
    public suspend fun waitForResult(requestId: String, pollSeconds: Int = 30, options: RequestOptions = RequestOptions()): MessageRequest {
        val (current, etag) = withETag(options) { o -> api.messages.getMessageRequest(GetMessageRequestParams(requestId), o) }
        return waitFor(current, etag, pollSeconds, options)
    }

    /** Waits for [request] unless it is already final. */
    public suspend fun waitForResult(request: MessageRequest, pollSeconds: Int = 30, options: RequestOptions = RequestOptions()): MessageRequest =
        if (request.status.isFinal()) request else waitForResult(request.id, pollSeconds, options)

    private suspend fun waitFor(start: MessageRequest, etag: String?, pollSeconds: Int, options: RequestOptions): MessageRequest {
        val wait = pollSeconds.coerceIn(1, 30)
        // The server holds each poll for up to `wait` seconds; give the attempt room beyond that.
        val o = if (options.timeout == null) options.copy(timeout = (wait + 15).seconds) else options
        var current = start
        var tag = etag
        while (!current.status.isFinal()) {
            if (tag == null) {
                clock.sleep(1.seconds)
                withETag(o) { opt -> api.messages.getMessageRequest(GetMessageRequestParams(current.id), opt) }.let { (c, t) -> current = c; tag = t }
                continue
            }
            try {
                val ifNoneMatch = tag
                withETag(o) { opt -> api.messages.getMessageRequest(GetMessageRequestParams(current.id, ifNoneMatch = ifNoneMatch, prefer = "wait=$wait"), opt) }
                    .let { (c, t) -> current = c; tag = t }
            } catch (e: ApiException) {
                if (e.status != 304) throw e // 304: unchanged within the wait
            }
        }
        return current
    }

    /**
     * Reads a typed attribute (`Power.Attributes.power`) of an endpoint read with attributes, without
     * a request. Check the state's `sampledAt` (via [CapabilityAttribute.find]) when freshness matters.
     */
    public fun <T> readAttribute(endpoint: Endpoint, attribute: CapabilityAttribute<T>): T? = attribute.read(endpoint.attributes)

    /** Reads a typed attribute of an endpoint by id, asking the device for a fresh value. */
    public suspend fun <T> readAttribute(endpointId: String, attribute: CapabilityAttribute<T>, options: RequestOptions = RequestOptions()): T? =
        attribute.read(endpoints.get(endpointId, fresh = true, options = options)?.attributes)

    private suspend fun <T> withETag(options: RequestOptions, read: suspend (RequestOptions) -> T): Pair<T, String?> {
        var etag: String? = null
        val value = read(
            options.copy(onResponse = { status, headers ->
                etag = headers["ETag"]
                options.onResponse?.invoke(status, headers)
            }),
        )
        return value to etag
    }

    private fun entityTag(header: String?, bodyEtag: String): String =
        header ?: if (bodyEtag.startsWith("\"") || bodyEtag.startsWith("W/\"")) bodyEtag else "\"$bodyEtag\""
}
