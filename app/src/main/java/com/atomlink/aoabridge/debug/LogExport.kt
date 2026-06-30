package com.atomlink.aoabridge.debug

import java.io.File

object LogExport {
    private val knownPrefixes = listOf("mavlink-", "mission-")

    fun latestJsonlLogs(filesDir: File): List<File> {
        val logDir = File(filesDir, "logs")
        if (!logDir.isDirectory) {
            return emptyList()
        }
        return knownPrefixes
            .mapNotNull { prefix ->
                logDir.listFiles()?.asSequence()
                    ?.filter { it.isFile && it.name.startsWith(prefix) && it.name.endsWith(".jsonl") }
                    ?.maxWithOrNull(compareBy<File> { it.lastModified() }.thenBy { it.name })
            }
            .distinctBy { it.absolutePath }
            .sortedBy { it.name }
    }
}
