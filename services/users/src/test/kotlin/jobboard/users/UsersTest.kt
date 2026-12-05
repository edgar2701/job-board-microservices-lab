package jobboard.users

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UsersTest {

    private fun fields(errors: List<FieldError>) = errors.map { it.field }

    @Test
    fun `an email without an at sign is rejected`() {
        val errors = validate(CreateUser("ada.example.co", "Ada", null))
        assertEquals(listOf("email"), fields(errors))
    }

    @Test
    fun `a blank display name is rejected`() {
        val errors = validate(CreateUser("ada@example.co", "   ", null))
        assertEquals(listOf("display_name"), fields(errors))
    }

    @Test
    fun `an 81 character display name is rejected`() {
        val errors = validate(CreateUser("ada@example.co", "x".repeat(81), null))
        assertEquals(listOf("display_name"), fields(errors))
    }

    @Test
    fun `length counts code points so 80 emoji are accepted and 81 are not`() {
        assertTrue(validate(CreateUser("ada@example.co", "😀".repeat(80), null)).isEmpty())
        assertEquals(
            listOf("display_name"),
            fields(validate(CreateUser("ada@example.co", "😀".repeat(81), null))),
        )
    }

    @Test
    fun `a 501 character bio is rejected and a null bio is fine`() {
        assertEquals(listOf("bio"), fields(validate(CreateUser("ada@example.co", "Ada", "b".repeat(501)))))
        assertTrue(validate(CreateUser("ada@example.co", "Ada", null)).isEmpty())
    }

    @Test
    fun `email is trimmed and lowercased`() {
        assertEquals("ada@example.co", normalizeEmail("  Ada@Example.CO "))
    }

    @Test
    fun `patch rejects a display name over 80 code points`() {
        val errors = validate(PatchUser(displayName = "x".repeat(81), bio = null))
        assertEquals(listOf("display_name"), fields(errors))
    }

    @Test
    fun `NUL and BEL are rejected in email, display name and bio, on create and on patch`() {
        for (ch in listOf("\u0000", "\u0007")) {
            assertEquals(listOf("email"), fields(validate(CreateUser("ada$ch@example.co", "Ada", null))), "email")
            assertEquals(listOf("display_name"), fields(validate(CreateUser("ada@example.co", "Ad${ch}a", null))), "name")
            assertEquals(listOf("bio"), fields(validate(CreateUser("ada@example.co", "Ada", "Hi${ch}"))), "bio")
            assertEquals(listOf("display_name"), fields(validate(PatchUser(displayName = "Ada$ch"))), "patch name")
            assertEquals(listOf("bio"), fields(validate(PatchUser(bio = JsonPrimitive("Hi$ch")))), "patch bio")
        }
    }

    @Test
    fun `a control character is still rejected after trimming the surrounding spaces`() {
        val body = buildJsonObject { put("display_name", JsonPrimitive("  \u0000Ada  ")) }
        val input = patchFromJson(body)
        assertEquals(listOf("display_name"), fields(validate(input.copy(displayName = input.displayName?.trim()))))
    }

    @Test
    fun `normal unicode is accepted in every field`() {
        assertTrue(validate(CreateUser("josé@example.co", "José 😀 Zoë", "Café ☕, naïve résumé")).isEmpty())
        assertTrue(validate(PatchUser(displayName = "Zoë 👩🏽‍💻", bio = JsonPrimitive("Crème brûlée"))).isEmpty())
    }

    @Test
    fun `patch accepts JSON null bio as a clear and rejects a number bio`() {
        assertTrue(validate(PatchUser(displayName = null, bio = JsonNull)).isEmpty())
        assertEquals(
            listOf("bio"),
            fields(validate(PatchUser(displayName = null, bio = JsonPrimitive(5)))),
        )
    }
}
