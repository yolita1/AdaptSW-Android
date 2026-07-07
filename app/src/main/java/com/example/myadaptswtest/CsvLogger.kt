package com.example.myadaptswtest

import android.content.Context
import java.io.File

class CsvLogger(private val context: Context) {

    private val fileName = "adaptsw_logs.csv"
    private val header   = "timeMs,nodeId,event,details\n"

    private fun file(): File = File(context.filesDir, fileName)

    fun log(timeMs: Long, nodeId: Int, event: String, details: String) {
        val f = file()
        if (!f.exists()) f.writeText(header)
        // On echappe les virgules dans details pour ne pas casser le CSV.
        val safe = "\"${details.replace("\"", "\"\"")}\""
        f.appendText("$timeMs,$nodeId,$event,$safe\n")
    }

    fun readAll(): String = if (file().exists()) file().readText() else "Aucun log."

    fun clear() { file().delete() }

    fun path(): String = file().absolutePath
}