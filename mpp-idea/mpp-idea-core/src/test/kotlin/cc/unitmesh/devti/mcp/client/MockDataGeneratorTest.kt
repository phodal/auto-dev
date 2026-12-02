package cc.unitmesh.devti.mcp.client

import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MockDataGeneratorTest {
    @Test
    fun schemaWithoutPropertiesProducesEmptyArguments() {
        assertTrue(MockDataGenerator.generateMockData(ToolSchema()).isEmpty())
    }

    @Test
    fun advertisedPropertiesStillProduceArguments() {
        val properties = Json.parseToJsonElement("""{"message":{"type":"string"}}""").jsonObject
        assertEquals("""{"message":"mock_message"}""", MockDataGenerator.generateMockData(ToolSchema(properties = properties)).toString())
    }
}
