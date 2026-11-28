package ai.djb.agent.core

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A registry-wide audit. These assertions are the ones that catch the mistakes you make
 * when adding tool number eighty-something: a duplicate name, a blank description, a
 * schema the provider will refuse, or a name the model cannot call.
 *
 * The tool list is built by reflection-free instantiation here because the real registry
 * needs an Android context; the specs are pure data, which is exactly what we want to
 * pin down.
 */
class ToolRegistryAuditTest {

    private val specFactories: List<() -> ToolSpec> = listOf(
        { ai.djb.agent.tools.MemoryTools.Remember().spec },
        { ai.djb.agent.tools.MemoryTools.Recall().spec },
        { ai.djb.agent.tools.SkillAuthoringTools.CreateSkill().spec },
        { ai.djb.agent.tools.SkillAuthoringTools.RunSkill().spec },
        { ai.djb.agent.tools.SkillAuthoringTools.ListSkills().spec },
        { ai.djb.agent.tools.PatternTools.SuggestPatterns().spec },
        { ai.djb.agent.tools.PatternTools.MineSkill().spec },
        { ai.djb.agent.tools.SelfCodeTools.ReadSource().spec },
        { ai.djb.agent.tools.SelfCodeTools.ProposePatch().spec },
        { ai.djb.agent.tools.SelfBuildTools.WriteFile().spec },
        { ai.djb.agent.tools.SelfBuildTools.Build().spec },
        { ai.djb.agent.tools.UpgradeTools.Promote().spec },
        { ai.djb.agent.tools.UpgradeTools.Rollback().spec },
        { ai.djb.agent.tools.UpdateTools.InstallUpdate().spec },
        { ai.djb.agent.tools.GrowthTools.Graduate().spec },
        { ai.djb.agent.tools.LearningTools.ExportTraining().spec },
        { ai.djb.agent.tools.SoulTools.WhoAmI().spec },
        { ai.djb.agent.tools.SoulTools.Promise_().spec },
        { ai.djb.agent.tools.CloudTools.WebFetch().spec },
        { ai.djb.agent.tools.CloudTools.CloudTask().spec },
        { ai.djb.agent.tools.VisionTools.Look().spec },
        { ai.djb.agent.tools.AdbTools.AdbShell().spec },
        { ai.djb.agent.tools.AdbTools.AdbClickText().spec },
    )

    @Test
    fun `every tool name is snake_case and callable`() {
        specFactories.forEach { spec ->
            val s = spec()
            assertTrue(
                "bad name: ${s.name}",
                s.name.matches(Regex("[a-z][a-z0-9_]{1,63}")),
            )
        }
    }

    @Test
    fun `no duplicate names`() {
        val names = specFactories.map { it().name }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `every description is present and within a size a model can use`() {
        specFactories.forEach { spec ->
            val s = spec()
            assertTrue("empty description: ${s.name}", s.description.isNotBlank())
            assertTrue("description too long: ${s.name}", s.description.length <= 2000)
        }
    }

    @Test
    fun `every sanitised schema is a valid object schema`() {
        specFactories.forEach { factory ->
            val spec = factory()
            val params = SchemaSanitizer.sanitize(spec.parameters)
            assertEquals("${spec.name}: root type", "object", params.optString("type"))
            assertTrue("${spec.name}: properties", params.has("properties"))
            if (params.has("required")) {
                val required = params.getJSONArray("required")
                val props = params.getJSONObject("properties")
                for (i in 0 until required.length()) {
                    assertTrue(
                        "${spec.name}: required '${required.getString(i)}' has no property",
                        props.has(required.getString(i)),
                    )
                }
            }
        }
    }

    @Test
    fun `high risk tools are explicitly marked`() {
        // Guard against a dangerous tool being registered as LOW by accident.
        val dangerous = listOf(
            ai.djb.agent.tools.SelfBuildTools.Build().spec,
            ai.djb.agent.tools.UpgradeTools.Promote().spec,
            ai.djb.agent.tools.UpdateTools.InstallUpdate().spec,
            ai.djb.agent.tools.GrowthTools.Graduate().spec,
            ai.djb.agent.tools.SelfCodeTools.ProposePatch().spec,
            ai.djb.agent.tools.AdbTools.AdbClickText().spec,
        )
        dangerous.forEach { spec ->
            assertTrue("${spec.name} must be HIGH risk", spec.risk == Risk.HIGH)
        }
    }

    @Test
    fun `every class referenced by the registry exists and is constructible`() {
        // The registry names classes in code, so a renamed or deleted tool class is a
        // compile error there — but a *spec* can still be built by a class that throws on
        // construction. Keeping this list honest is what makes the audit trustworthy.
        val classes = listOf(
            "ai.djb.agent.tools.MemoryTools\$Remember",
            "ai.djb.agent.tools.SkillAuthoringTools\$CreateSkill",
            "ai.djb.agent.tools.SelfBuildTools\$Build",
            "ai.djb.agent.tools.UpgradeTools\$Promote",
            "ai.djb.agent.tools.UpdateTools\$InstallUpdate",
            "ai.djb.agent.tools.SoulTools\$Promise_",
            "ai.djb.agent.tools.CloudTools\$WebFetch",
        )
        classes.forEach { fqn ->
            val clazz = Class.forName(fqn)
            val instance = clazz.getDeclaredConstructor().newInstance()
            assertTrue(instance is AgentTool)
        }
    }

    @Test
    fun `array parameters declare their items`() {
        specFactories.map { it() }.forEach { spec ->
            val props = spec.parameters.optJSONObject("properties") ?: return@forEach
            val keys = props.keys()
            while (keys.hasNext()) {
                val def = props.optJSONObject(keys.next()) ?: continue
                if (def.optString("type") == "array") {
                    assertTrue("${spec.name}: array without items", def.has("items") || def.has("enum"))
                }
            }
        }
    }

    @Test
    fun `required is a JSON array of strings, never an object`() {
        specFactories.map { it() }.forEach { spec ->
            if (spec.parameters.has("required")) {
                val raw = spec.parameters.get("required")
                assertTrue(
                    "${spec.name}: required must be an array (providers reject objects)",
                    raw is JSONArray,
                )
            }
        }
    }
}
