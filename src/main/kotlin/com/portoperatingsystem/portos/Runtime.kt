package com.portoperatingsystem.portos

import com.portoperatingsystem.portos.models.AttributeState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Walks a token-paginated list as a cold [Flow]: [fetch] gets each page (null token first), items are
 * read at [itemsPath] and the next token at [tokenPath]. Stops on an absent, empty or repeated token.
 */
public fun <T> paginate(
    tokenPath: String,
    itemsPath: String,
    itemSerializer: KSerializer<T>,
    fetch: suspend (token: String?) -> JsonElement?,
): Flow<T> = flow {
    var token: String? = null
    val seen = HashSet<String>()
    while (true) {
        val page = fetch(token)
        val items = getPath(page, itemsPath) as? JsonArray
        items?.forEach { emit(PortosJson.decodeFromJsonElement(itemSerializer, it)) }
        val next = (getPath(page, tokenPath) as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (next.isNullOrEmpty() || !seen.add(next)) return@flow
        token = next
    }
}

/** A capability message's name and direction (`in`: sent to the endpoint, `out`: emitted by it, `both`). */
public class CapabilityMessageInfo(public val name: String, public val direction: String) {
    override fun toString(): String = "$name ($direction)"
}

/** What every generated capability interface object describes. */
public abstract class CapabilityInterface(
    public val name: String,
    public val version: String,
    public val namespace: String,
    public val messages: List<CapabilityMessageInfo>,
) {
    override fun toString(): String = "$name@$version"
}

/**
 * A typed capability message ready to send: `Power.turnOff()`. [toJson] gives the wire envelope
 * `{"header": {"namespace", "name", "version"}, "body": ...}`.
 */
public class CapabilityMessage<B>(
    public val namespace: String,
    public val name: String,
    public val version: String,
    public val body: B,
    private val serializer: KSerializer<B>,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "header" to buildJsonObject {
                put("namespace", namespace)
                put("name", name)
                put("version", version)
            },
            "body" to PortosJson.encodeToJsonElement(serializer, body),
        ),
    )

    override fun toString(): String = "$namespace/$name@$version"
}

/** A typed capability attribute: `Power.Attributes.power.read(endpoint.attributes)`. */
public class CapabilityAttribute<T>(
    public val namespace: String,
    public val name: String,
    public val version: String,
    private val serializer: KSerializer<T>,
) {
    /** The attribute's state entry, matched by namespace and name. */
    public fun find(states: List<AttributeState>?): AttributeState? = states?.firstOrNull { it.namespace == namespace && it.name == name }

    /** The decoded attribute value; null when absent or when it does not decode. */
    public fun read(states: List<AttributeState>?): T? {
        val value = find(states)?.value ?: return null
        return UnionSupport.decode(JsonObject(value), serializer)
    }

    override fun toString(): String = "$namespace/$name@$version"
}
