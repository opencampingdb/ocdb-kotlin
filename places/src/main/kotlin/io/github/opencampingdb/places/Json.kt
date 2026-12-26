package io.github.opencampingdb.places

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** JSON that is not what was expected. */
internal class JsonError(message: String) : Exception(message)

/** Reads a JSON object from text that was downloaded, which may be anything. */
internal fun jsonObject(text: String): JSONObject =
    try {
        JSONObject(text)
    } catch (error: JSONException) {
        throw JsonError("not a JSON object: ${error.message}")
    } catch (_: StackOverflowError) {
        // Android's reader calls itself for each level.
        throw JsonError("not a JSON object: nested too deeply")
    }

/** The value for a key, or null when it is missing, null or not one `read` takes. */
internal fun <T : Any> JSONObject.known(key: String, read: (Any) -> T?): T? = opt(key)?.let(read)

/** The value for a key a record cannot do without. */
internal fun <T : Any> JSONObject.needed(key: String, read: (Any) -> T?): T = known(key, read) ?: throw JsonError("$key is missing or not of the type expected")

internal fun text(value: Any): String? = value as? String

internal fun textOrFlag(value: Any): String? = if (value is Boolean) (if (value) "yes" else "no") else text(value)

/** A whole number, however it is written: 5 or 5.0. */
internal fun long(value: Any): Long? =
    when (value) {
        is Int -> value.toLong()
        is Long -> value
        // Past 2^53 a double no longer holds every whole number.
        is Number -> value.toDouble().takeIf { it % 1.0 == 0.0 && it in -9007199254740992.0..9007199254740992.0 }?.toLong()
        else -> null
    }

internal fun int(value: Any): Int? = long(value)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

internal fun double(value: Any): Double? = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }

/** A list, or null when any item is not one `read` takes. */
internal fun <T : Any> list(value: Any, read: (Any) -> T?): List<T>? {
    if (value !is JSONArray) return null
    return List(value.length()) { value.opt(it)?.let(read) ?: return null }
}

/** An object by its keys, or null when any value is not one `read` takes. */
internal fun <T : Any> map(value: Any, read: (Any) -> T?): Map<String, T>? {
    if (value !is JSONObject) return null
    val out = LinkedHashMap<String, T>()
    for (key in value.keys()) out[key] = value.opt(key)?.let(read) ?: return null
    return out
}

/** An object as one of the package's classes, or null when it lacks something the class needs. */
internal fun <T : Any> record(value: Any, make: (JSONObject) -> T): T? =
    try {
        (value as? JSONObject)?.let(make)
    } catch (_: JsonError) {
        null
    }

/** `Name(a=1, b=2)`, with what is not known left out. */
internal fun describe(name: String, names: List<String>, values: List<Any?>): String =
    names.zip(values).filter { it.second != null }.joinToString(", ", "$name(", ")") { "${it.first}=${it.second}" }
