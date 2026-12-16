package com.damian.fotowidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun `parseVersionSegments soporta prefijo v y multiples segmentos`() {
        assertEquals(listOf(1, 7, 0), UpdateChecker.parseVersionSegments("v1.7.0"))
        assertEquals(listOf(1, 7, 0), UpdateChecker.parseVersionSegments("V1.7.0"))
        assertEquals(listOf(1, 12, 3), UpdateChecker.parseVersionSegments("1.12.3"))
        assertEquals(listOf(1, 6), UpdateChecker.parseVersionSegments("v1.6"))
        assertEquals(listOf(2, 0, 1), UpdateChecker.parseVersionSegments("v2.0.1-rc1"))
    }

    @Test
    fun `isRemoteNewer respeta prioridad major minor patch numericamente`() {
        // Misma versión (incluyendo 2 vs 3 segmentos equivalentes como v1.8 y 1.8.0)
        assertFalse(UpdateChecker.isRemoteNewer("v1.8.0", "1.8.0"))
        assertFalse(UpdateChecker.isRemoteNewer("v1.8", "1.8.0"))

        // Versión remota más vieja
        assertFalse(UpdateChecker.isRemoteNewer("v1.7.9", "1.8.0"))
        assertFalse(UpdateChecker.isRemoteNewer("v1.7", "1.8.0"))
        assertFalse(UpdateChecker.isRemoteNewer("v0.9.9", "1.0.0"))

        // Patch mayor
        assertTrue(UpdateChecker.isRemoteNewer("v1.8.1", "1.8.0"))
        assertTrue(UpdateChecker.isRemoteNewer("v1.8.10", "1.8.2"))

        // Minor mayor (incluyendo 10 > 9, que fallaría con comparación alfabética)
        assertTrue(UpdateChecker.isRemoteNewer("v1.9", "1.8.0"))
        assertTrue(UpdateChecker.isRemoteNewer("v1.9.0", "1.8.9"))
        assertTrue(UpdateChecker.isRemoteNewer("v1.10.0", "1.9.9"))

        // Major mayor
        assertTrue(UpdateChecker.isRemoteNewer("v2.0.0", "1.99.99"))
    }
}
