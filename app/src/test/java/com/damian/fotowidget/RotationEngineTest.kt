package com.damian.fotowidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class RotationEngineTest {

    private val zone = ZoneId.of("America/Argentina/Buenos_Aires")

    private fun ts(hour: Int, min: Int, sec: Int = 0, ms: Int = 0): Long {
        return LocalDateTime.of(2026, 12, 14, hour, min, sec, ms * 1_000_000)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
    }

    @Test
    fun `initial setup near 5m clock multiple adds extra adaptation wait ONLY once`() {
        // Inicializado a las 15:04:30 (faltan 30s < 60s para 15:05:00) -> adapta a 15:10:00
        val tInit = ts(15, 4, 30)
        val firstTarget = RotationEngine.computeNextTriggerMillis(
            nowMillis = tInit,
            intervalMinutes = 5,
            alignToClock = true,
            isInitialSetup = true,
            zone = zone
        )
        assertEquals(ts(15, 10, 0), firstTarget)

        // En el ciclo automático normal (isInitialSetup = false), incluso si se evalúa a las 15:09:50
        // (ej. tras desbloquear 10s antes de las 15:10), NO salta el turno de 15:10:00!
        val tUnlockBeforeSlot = ts(15, 9, 50)
        val nextRegular = RotationEngine.computeNextTriggerMillis(
            nowMillis = tUnlockBeforeSlot,
            intervalMinutes = 5,
            alignToClock = true,
            isInitialSetup = false,
            zone = zone
        )
        assertEquals(ts(15, 10, 0), nextRegular)
    }

    @Test
    fun `continuous 5m clock cycle advances strictly every 5 minutes without drift`() {
        val t1 = RotationEngine.computeNextTriggerMillis(ts(15, 5, 0, 50), 5, alignToClock = true, isInitialSetup = false, zone = zone)
        assertEquals(ts(15, 10, 0), t1)

        // Incluso si el timer entra 500ms antes (15:09:59.500), salta limpio a 15:15:00 sin repetir 15:10:00
        val t2 = RotationEngine.computeNextTriggerMillis(ts(15, 9, 59, 500), 5, alignToClock = true, isInitialSetup = false, zone = zone)
        assertEquals(ts(15, 15, 0), t2)
    }

    @Test
    fun `while locked rotates ONCE on first expiration and sleeps afterwards`() {
        val initialState = RotationEngine.State(
            intervalMinutes = 5,
            alignToClock = true,
            hasPhoto = true,
            lastUpdatedMillis = ts(15, 0, 0),
            nextScheduledMillis = ts(15, 5, 0),
            preUpdatedWhileLocked = false
        )

        // 15:05:00 con celular bloqueado -> DEBE rotar 1 sola vez y pasar alarma a NON_WAKEUP
        val firstLockTick = RotationEngine.onScheduledTrigger(
            state = initialState,
            nowMillis = ts(15, 5, 0),
            isLockedOrScreenOff = true,
            zone = zone
        )
        assertTrue(firstLockTick.shouldRotatePhoto)
        assertTrue(firstLockTick.newPreUpdatedWhileLocked)
        assertEquals(RotationEngine.AlarmKind.NON_WAKEUP, firstLockTick.alarmKind)
        assertEquals(ts(15, 10, 0), firstLockTick.nextTriggerMillis)

        // 15:10:00 sigue bloqueado -> NO vuelve a rotar ni despierta CPU
        val secondLockState = initialState.copy(
            lastUpdatedMillis = ts(15, 5, 0),
            nextScheduledMillis = firstLockTick.nextTriggerMillis,
            preUpdatedWhileLocked = true
        )
        val secondLockTick = RotationEngine.onScheduledTrigger(
            state = secondLockState,
            nowMillis = ts(15, 10, 0),
            isLockedOrScreenOff = true,
            zone = zone
        )
        assertFalse(secondLockTick.shouldRotatePhoto)
        assertTrue(secondLockTick.newPreUpdatedWhileLocked)
        assertEquals(RotationEngine.AlarmKind.NON_WAKEUP, secondLockTick.alarmKind)
    }

    @Test
    fun `unlocking after long lock keeps unseen pre-updated photo and schedules exact next slot without penalty`() {
        // Se bloqueó a las 15:02, pre-actualizó foto B a las 15:05, y el usuario desbloquea a las 15:23:40
        val lockedPreUpdatedState = RotationEngine.State(
            intervalMinutes = 5,
            alignToClock = true,
            hasPhoto = true,
            lastUpdatedMillis = ts(15, 5, 0),
            nextScheduledMillis = ts(15, 10, 0),
            preUpdatedWhileLocked = true
        )

        val unlockPlan = RotationEngine.onDeviceUnlocked(
            state = lockedPreUpdatedState,
            nowMillis = ts(15, 23, 40),
            zone = zone
        )

        // Ya tiene foto B sin ver -> la mantiene, limpia el flag de bloqueo, y programa 15:25:00 exacto (NO 15:30!)
        assertFalse(unlockPlan.shouldRotatePhoto)
        assertFalse(unlockPlan.newPreUpdatedWhileLocked)
        assertEquals(RotationEngine.AlarmKind.WAKEUP_EXACT, unlockPlan.alarmKind)
        assertEquals(ts(15, 25, 0), unlockPlan.nextTriggerMillis)
    }

    @Test
    fun `unlocking when NOT pre-updated and overdue immediately rotates photo`() {
        // Caso extremo: ahorro extremo del sistema impidió la alarma durante el bloqueo
        val staleLockedState = RotationEngine.State(
            intervalMinutes = 5,
            alignToClock = true,
            hasPhoto = true,
            lastUpdatedMillis = ts(15, 0, 0),
            nextScheduledMillis = ts(15, 5, 0),
            preUpdatedWhileLocked = false
        )

        val unlockPlan = RotationEngine.onDeviceUnlocked(
            state = staleLockedState,
            nowMillis = ts(15, 8, 10),
            zone = zone
        )

        assertTrue(unlockPlan.shouldRotatePhoto)
        assertFalse(unlockPlan.newPreUpdatedWhileLocked)
        assertEquals(RotationEngine.AlarmKind.WAKEUP_EXACT, unlockPlan.alarmKind)
        assertEquals(ts(15, 10, 0), unlockPlan.nextTriggerMillis)
    }

    @Test
    fun `idempotency guard prevents double rotation when in-process handler and alarm fire together`() {
        // El Handler en vivo rotó a las 15:05:00.005 y movió nextScheduledMillis a 15:10:00
        val alreadyRotatedState = RotationEngine.State(
            intervalMinutes = 5,
            alignToClock = true,
            hasPhoto = true,
            lastUpdatedMillis = ts(15, 5, 0, 5),
            nextScheduledMillis = ts(15, 10, 0),
            preUpdatedWhileLocked = false
        )

        // 60ms después llega el broadcast de AlarmManager (15:05:00.065)
        val duplicateBroadcastPlan = RotationEngine.onScheduledTrigger(
            state = alreadyRotatedState,
            nowMillis = ts(15, 5, 0, 65),
            isLockedOrScreenOff = false,
            zone = zone
        )

        assertFalse(duplicateBroadcastPlan.shouldRotatePhoto)
        assertEquals(ts(15, 10, 0), duplicateBroadcastPlan.nextTriggerMillis)
    }

    @Test
    fun `24h interval without clock alignment schedules exact 24 hours ahead`() {
        val now = ts(16, 20, 15)
        val next = RotationEngine.computeNextTriggerMillis(
            nowMillis = now,
            intervalMinutes = 1440,
            alignToClock = false,
            isInitialSetup = true,
            zone = zone
        )
        val expectedTomorrow = LocalDateTime.of(2026, 12, 15, 16, 20, 15)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        assertEquals(expectedTomorrow, next)
    }

    @Test
    fun `24h interval with clock alignment triggers at local midnight every day`() {
        val nowAfternoon = ts(16, 20, 0)
        val midnightTomorrow = LocalDateTime.of(2026, 12, 15, 0, 0, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val midnightDayAfter = LocalDateTime.of(2026, 12, 16, 0, 0, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        val first = RotationEngine.computeNextTriggerMillis(
            nowMillis = nowAfternoon,
            intervalMinutes = 1440,
            alignToClock = true,
            isInitialSetup = true,
            zone = zone
        )
        assertEquals(midnightTomorrow, first)

        // Si se inicializa a las 23:59:30 (< 60s para medianoche), espera a la medianoche siguiente
        val nearMidnightInit = RotationEngine.computeNextTriggerMillis(
            nowMillis = ts(23, 59, 30),
            intervalMinutes = 1440,
            alignToClock = true,
            isInitialSetup = true,
            zone = zone
        )
        assertEquals(midnightDayAfter, nearMidnightInit)

        // Cuando dispara a las 00:00:00.050 del día siguiente, programa las 00:00:00 del subsiguiente
        val afterTrigger = RotationEngine.computeNextTriggerMillis(
            nowMillis = midnightTomorrow + 50L,
            intervalMinutes = 1440,
            alignToClock = true,
            isInitialSetup = false,
            zone = zone
        )
        assertEquals(midnightDayAfter, afterTrigger)
    }
}
