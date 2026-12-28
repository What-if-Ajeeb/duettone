package com.duettone.standalone.data

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Atomic, restart-safe local persistence for proactive engine state.
 * Uses a small JSON file under the app's private files directory; every mutation is
 * written synchronously before returning so process kills / service restarts keep state.
 */
class ProactiveStore(private val file: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun load(): ProactiveState {
        if (!file.exists()) return ProactiveState()
        return runCatching {
            json.decodeFromString<ProactiveState>(file.readText())
        }.getOrElse { ProactiveState() }
    }

    fun save(state: ProactiveState) {
        file.parentFile?.mkdirs()
        val text = json.encodeToString(state)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }
}
