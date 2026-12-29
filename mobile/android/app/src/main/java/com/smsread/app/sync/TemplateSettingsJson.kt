package com.smsread.app.sync

import org.json.JSONArray
import org.json.JSONObject

/** Strict JSON types, bounds, and schema; a malformed response never replaces the cache. */
internal object TemplateSettingsJson {
    private fun JSONObject.exact(vararg expected: String) {
        require(keys().asSequence().toSet() == expected.toSet())
    }
    private fun JSONObject.string(key: String) = get(key) as? String ?: error("Invalid string field")
    private fun JSONObject.bool(key: String) = get(key) as? Boolean ?: error("Invalid boolean field")
    private fun JSONObject.integer(key: String): Long = when (val value = get(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> error("Invalid integer field")
    }
    private fun JSONObject.array(key: String, limit: Int): List<JSONObject> {
        val array = getJSONArray(key)
        require(array.length() <= limit)
        return (0 until array.length()).map(array::getJSONObject)
    }

    fun decode(profile: JSONObject, catalog: JSONObject): TemplateSettings {
        profile.exact("schema_version", "revision", "configured", "templates")
        require(profile.integer("schema_version") == 1L)
        val templates = profile.array("templates", 50).map { t ->
            t.exact("template_id", "bank_code", "sender", "direction", "unit", "pattern", "date_layout", "enabled")
            ManagedSmsTemplate(t.string("template_id"), t.string("bank_code"), t.string("sender"),
                t.string("direction"), t.string("unit"), t.string("pattern"),
                if (t.isNull("date_layout")) null else t.string("date_layout"), t.bool("enabled"))
        }
        catalog.exact("banks")
        val banks = catalog.array("banks", 100).map {
            it.exact("bank_code", "display_name_fa", "is_private")
            CatalogBank(it.string("bank_code"), it.string("display_name_fa"), it.bool("is_private"))
        }
        return TemplateSettings(TemplateProfile(profile.integer("revision"), profile.bool("configured"), templates), banks)
    }

    fun encodeProfile(settings: TemplateSettings): JSONObject {
        val templates = JSONArray()
        settings.profile.templates.forEach { t ->
            templates.put(JSONObject().put("template_id", t.id).put("bank_code", t.bankCode)
                .put("sender", t.sender).put("direction", t.direction).put("unit", t.unit)
                .put("pattern", t.pattern).put("date_layout", t.dateLayout ?: JSONObject.NULL)
                .put("enabled", t.enabled))
        }
        return JSONObject().put("schema_version", 1).put("revision", settings.profile.revision)
            .put("configured", settings.profile.configured).put("templates", templates)
    }

    fun encodeCatalog(settings: TemplateSettings): JSONObject {
        val banks = JSONArray()
        settings.banks.forEach {
            banks.put(JSONObject().put("bank_code", it.code).put("display_name_fa", it.displayName)
                .put("is_private", it.privateBank))
        }
        return JSONObject().put("banks", banks)
    }
}
