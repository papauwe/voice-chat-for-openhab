package de.schusterimweb.voicechat.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for the ToolCall parsing/description (TOOL_CALL conversation messages). */
class ToolCallTest {

    @Test
    fun `parses params with itemName and command`() {
        val call = ToolCall.fromContent(
            """{"id":"call_1","tool":"items_control","params":{"itemName":"Fernseher_Power","command":"ON"}}"""
        )!!
        assertEquals("items_control", call.tool)
        assertEquals("Fernseher_Power", call.itemName)
        assertEquals("ON", call.commandValue)
        assertNull(call.itemLabel)
    }

    @Test
    fun `parses arguments given as JSON string`() {
        val call = ToolCall.fromContent(
            """{"tool":"items_control","arguments":"{\"itemName\":\"Lampe\",\"command\":\"OFF\"}"}"""
        )!!
        assertEquals("items_control", call.tool)
        assertEquals("Lampe", call.itemName)
        assertEquals("OFF", call.commandValue)
    }

    @Test
    fun `describe prefers label and value`() {
        val call = ToolCall("items_control", "Fernseher_Power", "ON", "Fernseher")
        assertEquals("Fernseher → ON", call.describe())
    }

    @Test
    fun `describe without value is only the label`() {
        assertEquals("Temperatur", ToolCall("item-get-state", "Temp", null, "Temperatur").describe())
    }

    @Test
    fun `describe falls back to the technical item name`() {
        assertEquals(
            "Fernseher_Power → ON",
            ToolCall("items_control", "Fernseher_Power", "ON", null).describe(),
        )
        assertEquals("Fernseher_Power", ToolCall("items_control", "Fernseher_Power", null, null).describe())
    }

    @Test
    fun `describe falls back to the tool name without item`() {
        assertEquals("get_time", ToolCall("get_time", null, null, null).describe())
    }

    @Test
    fun `blank and non-JSON content are rejected`() {
        assertNull(ToolCall.fromContent(""))
        assertNull(ToolCall.fromContent("kein json"))
        assertNull(ToolCall.fromContent("""{"params":{"itemName":"x"}}""")) // no tool name
    }
}