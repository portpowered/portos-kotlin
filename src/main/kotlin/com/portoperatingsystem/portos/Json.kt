package com.portoperatingsystem.portos

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.serializer

/**
 * The JSON configuration every model uses: unknown keys are ignored, absent optional fields are
 * not written, and an absent nullable field reads as null.
 */
public val PortosJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/** Encodes a parameter or body value as JSON; null stays null. Generated operations call it. */
public inline fun <reified T> encodeParam(value: T?): JsonElement? =
    if (value == null) null else PortosJson.encodeToJsonElement(serializer<T>(), value)

/** Base of the generated open-union serializers: they decode and encode through [JsonElement]. */
public abstract class OpenUnionSerializer<T> : KSerializer<T> {
    override val descriptor: SerialDescriptor = JsonElement.serializer().descriptor

    /** Picks the variant for a JSON value. */
    public abstract fun fromJson(json: JsonElement): T

    /** Writes a value back as JSON. */
    public abstract fun toJson(value: T): JsonElement

    override fun deserialize(decoder: Decoder): T {
        val input = decoder as? JsonDecoder ?: throw SerializationException("Port OS models decode from JSON only")
        return fromJson(input.decodeJsonElement())
    }

    override fun serialize(encoder: Encoder, value: T) {
        val output = encoder as? JsonEncoder ?: throw SerializationException("Port OS models encode to JSON only")
        output.encodeJsonElement(toJson(value))
    }
}

/** Structural checks the generated union serializers use to pick a variant. */
public object UnionSupport {
    /** The string value of the discriminator property, or null when absent or not a string. */
    public fun tag(json: JsonElement, property: String): String? {
        val v = (json as? JsonObject)?.get(property) as? JsonPrimitive ?: return null
        return if (v.isString) v.content else null
    }

    /** Decodes json as one variant; null when it does not decode. */
    public fun <T> decode(json: JsonElement, deserializer: DeserializationStrategy<T>): T? =
        try {
            PortosJson.decodeFromJsonElement(deserializer, json)
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

    /** Whether json is an object holding every required key and every `path to value` constant. */
    public fun fits(json: JsonElement, required: List<String>, consts: List<Pair<List<String>, String>>): Boolean {
        if (json !is JsonObject) return false
        if (!required.all { it in json }) return false
        return consts.all { (path, want) ->
            var cur: JsonElement? = json
            for (seg in path) cur = (cur as? JsonObject)?.get(seg)
            val p = cur as? JsonPrimitive
            p != null && p.isString && p.content == want
        }
    }

    public fun isString(json: JsonElement): Boolean = json is JsonPrimitive && json.isString

    public fun isInteger(json: JsonElement): Boolean = json is JsonPrimitive && !json.isString && json.longOrNull != null

    public fun isNumber(json: JsonElement): Boolean = json is JsonPrimitive && !json.isString && json.doubleOrNull != null

    public fun isBoolean(json: JsonElement): Boolean = json is JsonPrimitive && !json.isString && json.booleanOrNull != null

    public fun isStringIn(json: JsonElement, vararg values: String): Boolean = isString(json) && (json as JsonPrimitive).content in values

    public fun isLongIn(json: JsonElement, vararg values: Long): Boolean = isInteger(json) && (json as JsonPrimitive).longOrNull in values.toList()
}

/** Reads a dotted path (`paginationContext.nextToken`) from a JSON value. */
public fun getPath(json: JsonElement?, path: String): JsonElement? {
    var cur: JsonElement? = json
    for (seg in path.split('.')) cur = (cur as? JsonObject)?.get(seg) ?: return null
    return cur
}

/** Returns a copy of json with value set at a dotted path; intermediate objects are copied. */
public fun withPath(json: JsonElement?, path: String, value: String): JsonElement {
    val head = path.substringBefore('.')
    val rest = path.substringAfter('.', "")
    val base = (json as? JsonObject)?.toMutableMap() ?: mutableMapOf()
    base[head] = if (rest.isEmpty()) JsonPrimitive(value) else withPath(base[head], rest, value)
    return JsonObject(base)
}

/** The text form of a JSON scalar for a URL: strings unquoted, null empty, objects as JSON. */
internal fun scalarText(v: JsonElement): String = when (v) {
    is JsonNull -> ""
    is JsonPrimitive -> v.content
    is JsonArray, is JsonObject -> v.toString()
}
