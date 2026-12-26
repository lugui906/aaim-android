package com.chinai3.android.server

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * A small persisted list of JSON objects in app-private storage.
 *
 * Favourites and the schedule are both "an ordered array of records the UI reads
 * directly", so they share this instead of each growing its own file handling.
 * Writes are atomic (tmp + rename) because a half-written file would make the
 * list silently empty on next launch.
 */
class JsonListStore(dir: File, private val fileName: String) {

    private val file = File(dir, fileName)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val items = ArrayList<JsonObject>()

    init {
        load()
    }

    @Synchronized
    private fun load() {
        items.clear()
        if (!file.isFile) return
        runCatching {
            val arr = json.parseToJsonElement(file.readText()) as JsonArray
            arr.forEach { if (it is JsonObject) items.add(it) }
        }.onFailure { Log.w(TAG, "$fileName unreadable, starting empty", it) }
    }

    @Synchronized
    private fun persist() {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "$fileName.tmp")
            tmp.writeText(json.encodeToString(JsonArray.serializer(), JsonArray(items.toList())))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "$fileName write failed", it) }
    }

    fun all(): List<JsonObject> = synchronized(lock) { items.toList() }

    /** Replace the whole list (used for deletes and toggles). */
    fun replaceAll(next: List<JsonObject>) {
        synchronized(lock) {
            items.clear()
            items.addAll(next)
            persist()
        }
    }

    /** Read-modify-write under one lock, so concurrent requests cannot interleave. */
    fun mutate(block: (MutableList<JsonObject>) -> Unit) {
        synchronized(lock) {
            block(items)
            persist()
        }
    }

    fun size(): Int = synchronized(lock) { items.size }

    private companion object {
        const val TAG = "JsonListStore"
    }
}
