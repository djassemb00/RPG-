package ai.djb.agent.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A schema bug already cost this project a hard HTTP 400 from every provider: `enum`
 * without `type` is invalid JSON Schema and strict backends reject the whole request. The
 * sanitiser is the fix; these tests keep it honest.
 */
class SchemaSanitizerTest {

    private fun objectSchema(vararg fields: Pair<String, JSONObject>): JSONObject =
        JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply { fields.forEach { (k, v) -> put(k, v) } })
        }

    @Test
    fun `enum without type gets a type`() {
        val schema = objectSchema(
            "mode" to JSONObject().put("enum", JSONArray().put("a").put("b")),
        )
        val out = SchemaSanitizer.sanitize(schema)
        val mode = out.getJSONObject("properties").getJSONObject("mode")
        assertTrue(mode.has("type"))
        assertTrue(mode.has("enum"))
    }

    @Test
    fun `existing types are preserved`() {
        val schema = objectSchema("count" to JSONObject().put("type", "integer"))
        val out = SchemaSanitizer.sanitize(schema)
        assertTrue(out.getJSONObject("properties").getJSONObject("count").getString("type") == "integer")
    }

    @Test
    fun `the root always declares an object type`() {
        val out = SchemaSanitizer.sanitize(JSONObject())
        assertTrue(out.optString("type") == "object")
        assertTrue(out.has("properties"))
    }

    @Test
    fun `required entries that are not declared properties are dropped`() {
        // Strict providers reject a required key with no matching property.
        val schema = objectSchema("a" to JSONObject().put("type", "string")).apply {
            put("required", JSONArray().put("a").put("ghost"))
        }
        val required = SchemaSanitizer.sanitize(schema).getJSONArray("required")
        val names = (0 until required.length()).map { required.getString(it) }
        assertTrue(names.contains("a"))
        assertFalse(names.contains("ghost"))
    }

    @Test
    fun `nested object properties are sanitised too`() {
        val nested = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().put(
                "inner",
                JSONObject().put("enum", JSONArray().put("x")),
            ))
        }
        val out = SchemaSanitizer.sanitize(objectSchema("outer" to nested))
        val inner = out.getJSONObject("properties").getJSONObject("outer")
            .getJSONObject("properties").getJSONObject("inner")
        assertTrue(inner.has("type"))
    }

    @Test
    fun `array item schemas are sanitised`() {
        val schema = objectSchema(
            "list" to JSONObject()
                .put("type", "array")
                .put("items", JSONObject().put("enum", JSONArray().put("y"))),
        )
        val items = SchemaSanitizer.sanitize(schema)
            .getJSONObject("properties").getJSONObject("list").getJSONObject("items")
        assertTrue(items.has("type"))
    }
}
