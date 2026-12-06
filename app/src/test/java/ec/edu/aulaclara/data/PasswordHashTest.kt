package ec.edu.aulaclara.data

import org.junit.Assert.*
import org.junit.Test

class PasswordHashTest {
    @Test fun saltsAreUniqueAndOnlyCorrectPasswordMatches() {
        val salt = PasswordHash.salt()
        val other = PasswordHash.salt()
        assertNotEquals(salt, other)
        val hash = PasswordHash.derive("EjemploSeguro2026", salt)
        assertNotEquals("EjemploSeguro2026", hash)
        assertTrue(PasswordHash.matches("EjemploSeguro2026", salt, hash))
        assertFalse(PasswordHash.matches("OtraClave2026", salt, hash))
        assertFalse(PasswordHash.matches("EjemploSeguro2026", "", ""))
        assertNotEquals(hash, PasswordHash.derive("EjemploSeguro2026", other))
    }
}
