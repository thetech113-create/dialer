package com.caller

import android.content.Context
import org.json.JSONObject

/** The names the user taught the assistant ("appa" is Nagaraj), kept on this phone only. */
internal class AssistantNames(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("assistant_names", Context.MODE_PRIVATE)

    fun all(): Map<String, AssistantPerson> = prefs.all.mapNotNull { (key, value) ->
        runCatching {
            val saved = JSONObject(value as String)
            key to AssistantPerson(saved.getString("name"), saved.getString("number"))
        }.getOrNull()
    }.toMap().toSortedMap()

    /** [spoken] is who the user said; it is kept the way spoken names are compared. */
    fun remember(spoken: String, person: AssistantPerson) {
        val saved = JSONObject().put("name", person.name).put("number", person.number)
        prefs.edit().putString(assistantNameKey(spoken), saved.toString()).apply()
    }

    fun forget(spoken: String) = prefs.edit().remove(assistantNameKey(spoken)).apply()
}
