// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.tossi.mcx.core.DataFile
import org.tossi.mcx.core.DataMessage
import org.tossi.mcx.core.DataStatus
import org.tossi.mcx.core.McxClient
import java.io.File
import java.security.MessageDigest

/**
 * Each user's MCData history on this phone, kept across restarts: one file per MCPTT ID (named by its hash) in the
 * app's private storage, which only this app can read. Written whole to a new file renamed over the old one, so a
 * crash mid-write never leaves half a history. At most [McxClient.MAX_MESSAGES] messages.
 */
internal class MessageStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "mcdata")

    fun load(mcpttId: String): List<DataMessage> {
        val f = file(mcpttId)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { read(arr.optJSONObject(it)) }.takeLast(McxClient.MAX_MESSAGES)
        } catch (e: Exception) {
            AppLog.failure("message history unreadable", e) // started again empty; the old file is replaced on save
            emptyList()
        }
    }

    fun save(mcpttId: String, list: List<DataMessage>) {
        try {
            dir.mkdirs()
            val arr = JSONArray()
            list.takeLast(McxClient.MAX_MESSAGES).forEach { arr.put(write(it)) }
            val tmp = File(dir, file(mcpttId).name + ".tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(file(mcpttId))) tmp.delete()
        } catch (e: Exception) {
            AppLog.failure("message history not saved", e)
        }
    }

    /** Forgets user's history (sign-out of that account from this phone). */
    fun clear(mcpttId: String) {
        file(mcpttId).delete()
    }

    private fun file(mcpttId: String): File {
        val h = MessageDigest.getInstance("SHA-256").digest(mcpttId.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, h.take(32) + ".json")
    }

    private fun write(m: DataMessage) = JSONObject().apply {
        put("id", m.id)
        put("conversation", m.conversation)
        put("thread", m.thread)
        put("group", m.group)
        put("from", m.from)
        put("outgoing", m.outgoing)
        m.text?.let { put("text", it) }
        m.file?.let { f ->
            put("file", JSONObject().apply {
                put("url", f.url)
                put("name", f.name)
                f.type?.let { put("type", it) }
                f.size?.let { put("size", it) }
            })
        }
        put("at", m.atMillis)
        put("status", m.status.name)
        put("disposition", m.disposition)
    }

    private fun read(o: JSONObject?): DataMessage? {
        if (o == null) return null
        return try {
            val file = o.optJSONObject("file")?.let { f ->
                DataFile(f.getString("url"), f.getString("name"), f.optString("type").ifEmpty { null },
                    if (f.has("size")) f.getLong("size") else null)
            }
            DataMessage(
                id = o.getString("id"), conversation = o.getString("conversation"), thread = o.getString("thread"),
                group = o.getBoolean("group"), from = o.getString("from"), outgoing = o.getBoolean("outgoing"),
                text = if (o.has("text")) o.getString("text") else null, file = file, atMillis = o.getLong("at"),
                status = DataStatus.valueOf(o.getString("status")), disposition = o.optInt("disposition"),
            )
        } catch (e: Exception) {
            null // one bad entry does not lose the rest
        }
    }
}
