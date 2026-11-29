package ai.djb.agent.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the tool-selection layer.
 *
 * Why this file exists: before selection, every model call carried all ~101 specs
 * (about 3,650 tokens) on every step. These tests pin the behaviour that makes the
 * smaller menu safe — the core tools never disappear, a gated capability is never
 * offered when it isn't live, and the same task always yields the same menu.
 */
class ToolSelectorTest {

    private fun spec(name: String, desc: String = "", risk: Risk = Risk.LOW) =
        ToolSpec(name = name, description = desc, parameters = JSONObject(), risk = risk)

    /** A compact stand-in catalogue covering the shapes the rules care about. */
    private val catalogue = listOf(
        spec("read_screen", "read the visible screen"),
        spec("device_info", "battery, storage, android version"),
        spec("who_am_i", "identity and state"),
        spec("remember", "save a note"),
        spec("recall", "read notes"),
        spec("wait", "pause"),
        spec("click_text", "tap a button by its text"),
        spec("write_text", "type text into the focused field"),
        spec("swipe", "scroll the screen"),
        spec("launch_app", "open an application"),
        spec("open_url", "open a web page"),
        spec("web_search", "search the internet"),
        spec("capture_photo", "take a picture with the camera"),
        spec("set_alarm", "set an alarm"),
        spec("set_volume", "change the volume"),
        spec("compose_sms", "write a message"),
        spec("export_backup", "export a backup"),
        spec("check_update", "check for a new version"),
        spec("run_skill", "run a saved skill"),
        spec("create_skill", "author a new skill"),
        spec("source_read", "read the app's own source code"),
        spec("self_patch", "rewrite its own source"),
        spec("run_shell", "run a shell command"),
        spec("shell_capability", "report shell capability"),
        spec("adb_tap", "tap through adb"),
        spec("adb_status", "adb connection status"),
    )

    @Test
    fun `core tools are always in the menu even when the task mentions nothing`() {
        val menu = ToolSelector.select(catalogue, task = "مرحبا", recent = emptyList())
        val names = menu.map { it.name }
        for (core in ToolSelector.ALWAYS) {
            assertTrue("core tool '$core' must always survive", names.contains(core))
        }
    }

    @Test
    fun `the menu is far smaller than the catalogue`() {
        val menu = ToolSelector.select(catalogue, task = "كم نسبة البطارية؟")
        assertTrue("menu must be capped, was ${menu.size}", menu.size <= ToolSelector.MAX)
        assertTrue("menu must be materially smaller than ${catalogue.size}", menu.size < catalogue.size)
    }

    @Test
    fun `a task about battery pulls in device_info`() {
        val menu = ToolSelector.select(catalogue, task = "كم نسبة البطارية في الهاتف؟")
        assertTrue("battery task must surface device_info", menu.any { it.name == "device_info" })
    }

    @Test
    fun `an arabic task about tapping pulls in the click tools`() {
        val menu = ToolSelector.select(catalogue, task = "انقر على زر الإرسال في الشاشة")
        val names = menu.map { it.name }
        assertTrue("expected click_text in $names", names.contains("click_text"))
    }

    @Test
    fun `an english task about searching pulls in web_search`() {
        val menu = ToolSelector.select(catalogue, task = "search the internet for a recipe")
        assertTrue(menu.any { it.name == "web_search" })
    }

    @Test
    fun `shell tools are withheld when shell is unavailable`() {
        val menu = ToolSelector.select(
            catalogue,
            task = "run a shell command to list files",
            env = ToolSelector.Environment(shellAvailable = false, adbPaired = false),
        )
        val names = menu.map { it.name }
        assertFalse("run_shell must not be offered without shell", names.contains("run_shell"))
        assertFalse("shell_capability is equally useless", names.contains("shell_capability"))
    }

    @Test
    fun `shell tools appear once shell is available`() {
        val menu = ToolSelector.select(
            catalogue,
            task = "run a shell command",
            env = ToolSelector.Environment(shellAvailable = true),
        )
        assertTrue(menu.any { it.name == "run_shell" })
    }

    @Test
    fun `adb tools are withheld when nothing is paired`() {
        val menu = ToolSelector.select(
            catalogue,
            task = "tap through adb on the device",
            env = ToolSelector.Environment(adbPaired = false),
        )
        val names = menu.map { it.name }
        assertFalse("adb_tap must not be offered while unpaired", names.contains("adb_tap"))
        assertFalse(names.contains("adb_status"))
    }

    @Test
    fun `adb tools appear when a device is paired`() {
        val menu = ToolSelector.select(
            catalogue,
            task = "tap through adb",
            env = ToolSelector.Environment(adbPaired = true),
        )
        assertTrue(menu.any { it.name == "adb_tap" })
    }

    @Test
    fun `a tool used in the previous step stays in the menu`() {
        // The task text says nothing about skills, so only stickiness can keep it.
        val menu = ToolSelector.select(
            catalogue,
            task = "متابعة",
            recent = listOf("run_skill"),
        )
        assertTrue("a just-used tool must not vanish", menu.any { it.name == "run_skill" })
    }

    @Test
    fun `stickiness expires so dead ends do not stick forever`() {
        val recent = listOf("a1", "a2", "a3", "run_skill")
        val menu = ToolSelector.select(catalogue, task = "متابعة", recent = recent)
        assertFalse(
            "a tool used more than ${ToolSelector.STICKY_STEPS} steps ago should age out",
            menu.any { it.name == "run_skill" },
        )
    }

    @Test
    fun `the last tool result influences the menu`() {
        // The task is vague; the previous output mentions the camera.
        val menu = ToolSelector.select(
            catalogue,
            task = "أكمل",
            lastResult = "لم أجد كاميرا متاحة، هل تريد صورة؟",
        )
        assertTrue(menu.any { it.name == "capture_photo" })
    }

    @Test
    fun `selection is deterministic for the same inputs`() {
        val first = ToolSelector.select(catalogue, "انقر على الزر ثم اكتب نصًا").map { it.name }
        val second = ToolSelector.select(catalogue, "انقر على الزر ثم اكتب نصًا").map { it.name }
        assertEquals("same inputs must produce the same menu", first, second)
    }

    @Test
    fun `a tiny catalogue is returned whole rather than padded with nothing`() {
        val tiny = listOf(spec("read_screen"), spec("who_am_i"))
        val menu = ToolSelector.select(tiny, "أي شيء")
        assertEquals(2, menu.size)
    }

    @Test
    fun `an empty catalogue yields an empty menu instead of crashing`() {
        assertTrue(ToolSelector.select(emptyList(), "أي شيء").isEmpty())
    }

    @Test
    fun `a buried tool is still reachable through its description`() {
        // "photograph" matches no alias and no name word, only the description.
        val only = listOf(
            spec("read_screen"), spec("who_am_i"), spec("device_info"),
            spec("remember"), spec("recall"), spec("wait"),
            spec("take_picture", "capture a photograph of the surroundings"),
            spec("export_backup"), spec("check_update"), spec("run_skill"),
            spec("create_skill"), spec("source_read"), spec("self_patch"),
            spec("set_alarm"), spec("set_volume"),
        )
        val menu = ToolSelector.select(only, "take a photograph please")
        assertTrue(menu.any { it.name == "take_picture" })
    }
}
