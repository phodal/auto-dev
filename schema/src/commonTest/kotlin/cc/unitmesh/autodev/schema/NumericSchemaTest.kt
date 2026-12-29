package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NumericSchemaTest {
    private fun accepts(schema: String, data: String, draft: String): Boolean =
        CompiledSchema(Json.parseToJsonElement(schema), draft).check(Json.parseToJsonElement(data))

    @Test
    fun keepsDecimalMultiplesAndRejectsNearbyValues() {
        for (draft in listOf("2020-12", "7")) {
            assertTrue(accepts("""{"multipleOf":2}""", "10", draft))
            assertFalse(accepts("""{"multipleOf":2}""", "7", draft))
            assertTrue(accepts("""{"multipleOf":1.5}""", "0", draft))
            assertTrue(accepts("""{"multipleOf":1.5}""", "4.5", draft))
            assertTrue(accepts("""{"multipleOf":1.5}""", "-4.5", draft))
            assertFalse(accepts("""{"multipleOf":1.5}""", "35", draft))
            assertTrue(accepts("""{"multipleOf":0.0001}""", "0.0075", draft))
            assertFalse(accepts("""{"multipleOf":0.0001}""", "0.00751", draft))
            assertTrue(accepts("""{"type":"integer","multipleOf":1e-8}""", "12391239123", draft))
        }
    }

    @Test
    fun handlesOverflowingQuotientsWithoutTreatingEveryLargeIntegerAsAMultiple() {
        for (draft in listOf("2020-12", "7")) {
            assertTrue(accepts("""{"type":"integer","multipleOf":0.5}""", "1e308", draft))
            assertTrue(accepts("""{"type":"integer","multipleOf":0.5}""", "-1e308", draft))
            assertFalse(accepts("""{"type":"integer","multipleOf":0.123456789}""", "1e308", draft))
        }
    }

    @Test
    fun keepsDecimalPathAndExtremeIeeeBounds() {
        for (draft in listOf("2020-12", "7")) {
            assertTrue(accepts("""{"multipleOf":0.1}""", "0.3", draft))
            assertTrue(accepts("""{"multipleOf":0.1}""", "1.2", draft))
            assertFalse(accepts("""{"multipleOf":0.1}""", "0.30000000000000004", draft))
            assertTrue(accepts("""{"multipleOf":-1.5}""", "-4.5", draft))
            assertTrue(accepts("""{"type":"integer","multipleOf":0.5}""", "1.7976931348623157e308", draft))
            assertTrue(accepts("""{"multipleOf":5e-324}""", "5e-324", draft))
            assertFalse(accepts("""{"multipleOf":0.5}""", "5e-324", draft))
            assertTrue(accepts("""{"multipleOf":3e-320}""", "1e-300", draft))
            assertFalse(accepts("""{"multipleOf":6.7e100}""", "1.23456789e-222", draft))
        }
    }
}
