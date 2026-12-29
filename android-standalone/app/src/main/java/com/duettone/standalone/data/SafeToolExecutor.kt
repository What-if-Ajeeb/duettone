package com.duettone.standalone.data

import android.content.Context
import java.io.File

/**
 * Executes ONLY read-only tools from [ProactiveEngine.SAFE_TOOL_ALLOWLIST]
 * after the user explicitly approves a pending [ProactiveApproval] card.
 *
 * All file access is restricted to app-private managed proactive/memory files
 * (HEARTBEAT.md, tasks.json, USER.md, MEMORY.md, and memory topics). No shell,
 * network, notification mutation, or arbitrary path access is possible here.
 */
object SafeToolExecutor {

    data class ExecutionResult(
        val output: String,
        val executedCount: Int,
    )

    fun execute(context: Context, approval: ProactiveApproval): ExecutionResult {
        val appCtx = context.applicationContext
        val outputs = mutableListOf<String>()
        var executed = 0
        approval.actions.forEachIndexed { index, action ->
            if (!ProactiveEngine.isSafeTool(action.tool)) {
                outputs += "${index + 1}. ${action.tool} blocked: tool not allowlisted"
                return@forEachIndexed
            }
            executed++
            val result = runCatching { executeOne(appCtx, action) }
                .getOrElse { "error: ${it.javaClass.simpleName}" }
            outputs += "${index + 1}. ${action.tool} (${action.summary}): $result"
        }
        val combined = outputs.joinToString("\n").trim().take(ProactiveEngine.MAX_APPROVAL_RESULT_CHARS)
        return ExecutionResult(
            output = combined.ifBlank { "No safe actions executed" },
            executedCount = executed,
        )
    }

    private fun executeOne(context: Context, action: ProposedAction): String {
        return when (action.tool) {
            "read_file" -> readManagedFile(context, ProactiveEngine.resolveSafeFileKey(action.summary))
            "list_files" -> listManagedFiles(context)
            "search_files" -> searchManagedFiles(context, ProactiveEngine.extractSearchQuery(action.summary))
            "get_tasks" -> {
                SchedulerManager.init(context)
                SchedulerManager.formatListForCli(context).take(700)
            }
            "read_memory" -> {
                MemoryManager.init(context)
                MemoryManager.view(context).take(800)
            }
            else -> "blocked: tool not allowlisted"
        }
    }

    private fun managedFiles(context: Context): List<Pair<String, File>> {
        val schedulerDir = File(context.filesDir, "opencode_scheduler")
        val memoryDir = File(context.filesDir, "opencode_memory")
        val list = mutableListOf<Pair<String, File>>()
        list += "HEARTBEAT.md" to File(schedulerDir, "HEARTBEAT.md")
        list += "tasks.json" to File(schedulerDir, "tasks.json")
        list += "USER.md" to File(memoryDir, "USER.md")
        list += "MEMORY.md" to File(memoryDir, "MEMORY.md")
        val topicsDir = File(memoryDir, "topics")
        topicsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".md") }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                list += "topic:${file.name.removeSuffix(".md")}" to file
            }
        return list
    }

    private fun readManagedFile(context: Context, key: String): String {
        val file = managedFiles(context).firstOrNull { it.first == key }?.second
            ?: return "file not found: $key"
        if (!file.exists() || !file.isFile) return "file not found: $key"
        val text = runCatching { file.readText() }.getOrElse { return "unreadable: $key" }
        return text.trim().ifBlank { "(empty $key)" }.take(800)
    }

    private fun listManagedFiles(context: Context): String {
        val existing = managedFiles(context).filter { it.second.exists() && it.second.isFile }
        if (existing.isEmpty()) return "(no managed files)"
        return existing.joinToString("\n") { (name, file) ->
            "$name (${file.length()} bytes)"
        }.take(800)
    }

    private fun searchManagedFiles(context: Context, query: String): String {
        if (query.isBlank()) return "missing search query"
        val matches = mutableListOf<String>()
        val q = query.trim()
        for ((name, file) in managedFiles(context)) {
            if (!file.exists() || !file.isFile) continue
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            lines.forEachIndexed { idx, line ->
                if (matches.size < 10 && line.contains(q, ignoreCase = true)) {
                    matches += "$name:${idx + 1}: ${line.trim().take(120)}"
                }
            }
            if (matches.size >= 10) break
        }
        return if (matches.isEmpty()) "no matches for \"$q\""
        else matches.joinToString("\n").take(1000)
    }
}
