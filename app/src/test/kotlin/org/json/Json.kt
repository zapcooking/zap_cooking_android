package org.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Working stand-ins for the parts the app uses, so unit tests can run its real repositories. */
class JSONObject() {
    internal val map = LinkedHashMap<String, Any>()

    constructor(json: String) : this() {
        map.putAll(read { from(Json.parseToJsonElement(json).jsonObject) as JSONObject }.map)
    }

    fun put(key: String, value: Any?): JSONObject = apply { if (value == null) map.remove(key) else map[key] = value }
    fun put(key: String, value: Int): JSONObject = put(key, value as Any)
    fun put(key: String, value: Long): JSONObject = put(key, value as Any)
    fun put(key: String, value: Boolean): JSONObject = put(key, value as Any)

    fun keys(): Iterator<String> = map.keys.iterator()
    fun length(): Int = map.size
    fun get(key: String): Any = map[key] ?: throw JSONException("No value for $key")
    fun getString(key: String): String = get(key).toString()
    fun getInt(key: String): Int = read { getString(key).toInt() }
    fun getLong(key: String): Long = read { getString(key).toLong() }
    fun getJSONArray(key: String): JSONArray = read { get(key) as JSONArray }

    override fun toString() = element(this).toString()
}

/** See [JSONObject]. */
class JSONArray() {
    internal val list = ArrayList<Any>()

    constructor(json: String) : this() {
        list.addAll(read { from(Json.parseToJsonElement(json).jsonArray) as JSONArray }.list)
    }

    fun put(value: Any?): JSONArray = apply { list += value!! }
    fun length(): Int = list.size
    fun get(index: Int): Any = list.getOrNull(index) ?: throw JSONException("No value at $index")
    fun getString(index: Int): String = get(index).toString()
    fun getJSONObject(index: Int): JSONObject = read { get(index) as JSONObject }

    override fun toString() = element(this).toString()
}

class JSONException(message: String) : Exception(message)

private fun <T> read(what: () -> T): T = try { what() } catch (e: Exception) { throw JSONException(e.toString()) }

private fun from(value: JsonElement): Any = when (value) {
    is JsonObject -> JSONObject().also { o -> value.forEach { (k, v) -> if (v !is JsonNull) o.put(k, from(v)) } }
    is JsonArray -> JSONArray().also { a -> value.forEach { a.put(from(it)) } }
    is JsonPrimitive -> value.content
}

private fun element(value: Any): JsonElement = when (value) {
    is JSONObject -> JsonObject(value.map.mapValues { element(it.value) })
    is JSONArray -> JsonArray(value.list.map(::element))
    is Number -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}
