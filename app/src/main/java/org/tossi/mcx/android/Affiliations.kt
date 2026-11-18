// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.content.Context

/**
 * The group each user stays affiliated to (the idea of TS 24.379 §9.2, kept on the phone in v1). A user who joined a
 * group is joined to it again after every sign-in, app restart and reconnect, without touching the app, until they
 * leave it. Kept per MCPTT ID, so another user signing in on the same phone does not inherit it.
 */
internal class Affiliations(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun group(mcpttId: String): String? = prefs.getString(key(mcpttId), null)

    fun affiliate(mcpttId: String, groupUri: String) {
        prefs.edit().putString(key(mcpttId), groupUri).apply()
    }

    fun deaffiliate(mcpttId: String) {
        prefs.edit().remove(key(mcpttId)).apply()
    }

    /** The groups this user switched off ("Listen" off): their group calls do not ring this phone. */
    fun muted(mcpttId: String): Set<String> = prefs.getStringSet(mutedKey(mcpttId), emptySet()).orEmpty().toSet()

    fun setMuted(mcpttId: String, groups: Set<String>) {
        prefs.edit().putStringSet(mutedKey(mcpttId), groups).apply()
    }

    /** The group this user's PTT talks on (the channel knob); null: never chosen. */
    fun selected(mcpttId: String): String? = prefs.getString(selectedKey(mcpttId), null)

    fun setSelected(mcpttId: String, groupUri: String) {
        prefs.edit().putString(selectedKey(mcpttId), groupUri).apply()
    }

    private fun selectedKey(mcpttId: String) = "selected:$mcpttId"
    private fun key(mcpttId: String) = "group:$mcpttId"
    private fun mutedKey(mcpttId: String) = "muted:$mcpttId"

    private companion object {
        const val PREFS = "tossi-mcx-affiliations"
    }
}
