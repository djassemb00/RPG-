package ai.djb.agent.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fine-tuning data quality. Exporting failures as successes would train the model to be
 * confidently wrong, which is worse than not training at all — so the shape of what
 * reaches the provider is asserted here.
 */
class TrainingDataTest {

    // Reaches the companion shaper only: TrainingData itself needs a JsonStore, and a
    // unit test should not depend on the filesystem to check a wire format.
    private fun jsonlFor(examples: List<TrainingData.Example>): List<JSONObject> =
        examples.map { ex -> TrainingData.shapeOnly("test-agent")(ex) }

    @Test
    fun `each line is a complete chat conversation`() {
        val lines = jsonlFor(listOf(
            TrainingData.Example("رتب اجتماعي", listOf("a", "b"), "done"),
        ))
        assertEquals(1, lines.size)
        val messages = lines[0].getJSONArray("messages")
        assertEquals(3, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("assistant", messages.getJSONObject(2).getString("role"))
    }

    @Test
    fun `the assistant target contains the tool sequence`() {
        val line = jsonlFor(listOf(
            TrainingData.Example("task", listOf("read_screen", "tap"), "ok"),
        ))[0]
        val assistant = line.getJSONArray("messages").getJSONObject(2).getString("content")
        assertTrue(assistant.contains("read_screen"))
        assertTrue(assistant.contains("tap"))
    }

    @Test
    fun `an empty example list produces no lines`() {
        assertTrue(jsonlFor(emptyList()).isEmpty())
    }
}
