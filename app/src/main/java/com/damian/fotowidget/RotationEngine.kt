package com.damian.fotowidget

import java.time.Instant
import java.time.ZoneId

/**
 * Motor determinístico y testeable de decisiones de rotación y cálculo de horarios.
 *
 * Reglas clave:
 * 1. El margen extra para múltiplos del reloj (`alignToClock`) solo se aplica cuando el widget
 *    recién se inicializa o cambia manualmente (`isInitialSetup = true`). Todas las rotaciones
 *    posteriores siguen el intervalo exacto sin acumular ni reiniciar esperas extra.
 * 2. Cuando el celular está bloqueado o con pantalla apagada, el widget se actualiza UNA SOLA VEZ
 *    (`preUpdatedWhileLocked = true`) y deja la alarma siguiente en modo `NON_WAKEUP` (0% gasto de
 *    batería durante horas de bloqueo, pero con una foto nueva ya renderizada esperando al usuario).
 * 3. Al desbloquear, si ya había foto pre-actualizada durante el bloqueo, se conserva esa foto nueva
 *    sin volver a sortear ni agregar espera extra, y se reactiva la alarma exacta `WAKEUP` para el
 *    siguiente turno normal. Si no había podido pre-actualizarse y estaba vencido, rota al instante.
 */
object RotationEngine {

    enum class AlarmKind {
        NONE,
        WAKEUP_EXACT,
        NON_WAKEUP
    }

    data class State(
        val intervalMinutes: Int,
        val alignToClock: Boolean,
        val hasPhoto: Boolean,
        val lastUpdatedMillis: Long,
        val nextScheduledMillis: Long,
        val preUpdatedWhileLocked: Boolean
    )

    data class ActionPlan(
        val shouldRotatePhoto: Boolean,
        val newPreUpdatedWhileLocked: Boolean,
        val alarmKind: AlarmKind,
        val nextTriggerMillis: Long
    )

    fun computeNextTriggerMillis(
        nowMillis: Long,
        intervalMinutes: Int,
        alignToClock: Boolean,
        isInitialSetup: Boolean,
        zone: ZoneId = ZoneId.systemDefault()
    ): Long {
        if (intervalMinutes <= 0) return 0L
        val intervalMs = intervalMinutes.toLong().coerceAtLeast(1L) * 60_000L
        if (!alignToClock) {
            return nowMillis + intervalMs
        }

        val minLeadMs = if (isInitialSetup) {
            minOf(intervalMs / 3L, 60_000L).coerceAtLeast(15_000L)
        } else {
            2_000L
        }

        val nowZdt = Instant.ofEpochMilli(nowMillis).atZone(zone)

        // Para múltiplos de 24 horas (1440 min), alinear exactamente a la medianoche local (00:00:00)
        // respetando cambios de huso/DST.
        if (intervalMinutes >= 1440 && intervalMinutes % 1440 == 0) {
            val stepDays = (intervalMinutes / 1440).toLong()
            var targetDate = nowZdt.toLocalDate().plusDays(stepDays)
            var nextTrigger = targetDate.atStartOfDay(zone).toInstant().toEpochMilli()
            if (nextTrigger - nowMillis < minLeadMs) {
                targetDate = targetDate.plusDays(stepDays)
                nextTrigger = targetDate.atStartOfDay(zone).toInstant().toEpochMilli()
            }
            return nextTrigger
        }

        val startOfDayMillis = nowZdt.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val elapsedToday = (nowMillis - startOfDayMillis).coerceAtLeast(0L)
        var nextTrigger = startOfDayMillis + ((elapsedToday / intervalMs) + 1L) * intervalMs

        if (nextTrigger - nowMillis < minLeadMs) {
            nextTrigger += intervalMs
        }

        return nextTrigger
    }

    fun isDue(state: State, nowMillis: Long, toleranceMs: Long = 1_500L): Boolean {
        if (!state.hasPhoto) return true
        if (state.intervalMinutes <= 0) return false
        return if (state.nextScheduledMillis > 0L) {
            nowMillis + toleranceMs >= state.nextScheduledMillis
        } else {
            (nowMillis - state.lastUpdatedMillis) >= state.intervalMinutes.toLong() * 60_000L
        }
    }

    /**
     * Evalúa qué hacer cuando dispara una alarma programada, el timer en vivo o ACTION_TIME_TICK.
     */
    fun onScheduledTrigger(
        state: State,
        nowMillis: Long,
        isLockedOrScreenOff: Boolean,
        zone: ZoneId = ZoneId.systemDefault()
    ): ActionPlan {
        if (state.intervalMinutes <= 0) {
            return if (!state.hasPhoto) {
                ActionPlan(true, false, AlarmKind.NONE, 0L)
            } else {
                ActionPlan(false, false, AlarmKind.NONE, 0L)
            }
        }

        // Protección idempotente: si el Handler en vivo ya rotó hace milisegundos y movió nextScheduledMillis
        // al futuro, el broadcast de AlarmManager no vuelve a rotar.
        if (!isDue(state, nowMillis, toleranceMs = 1_500L)) {
            val kind = if (isLockedOrScreenOff && state.preUpdatedWhileLocked) {
                AlarmKind.NON_WAKEUP
            } else {
                AlarmKind.WAKEUP_EXACT
            }
            return ActionPlan(
                shouldRotatePhoto = false,
                newPreUpdatedWhileLocked = state.preUpdatedWhileLocked && isLockedOrScreenOff,
                alarmKind = kind,
                nextTriggerMillis = state.nextScheduledMillis
            )
        }

        val nextSlot = computeNextTriggerMillis(
            nowMillis = nowMillis,
            intervalMinutes = state.intervalMinutes,
            alignToClock = state.alignToClock,
            isInitialSetup = false,
            zone = zone
        )

        if (!isLockedOrScreenOff) {
            // Pantalla activa y desbloqueada: rotar inmediatamente y programar próxima exacta con WAKEUP
            return ActionPlan(
                shouldRotatePhoto = true,
                newPreUpdatedWhileLocked = false,
                alarmKind = AlarmKind.WAKEUP_EXACT,
                nextTriggerMillis = nextSlot
            )
        }

        // Celular bloqueado o pantalla apagada:
        return if (!state.preUpdatedWhileLocked) {
            // Primera vez desde que se bloqueó -> actualizar UNA SOLA VEZ en segundo plano para que
            // al desbloquear el usuario ya tenga foto nueva al instante, y pasar a NON_WAKEUP (0 gasto).
            ActionPlan(
                shouldRotatePhoto = true,
                newPreUpdatedWhileLocked = true,
                alarmKind = AlarmKind.NON_WAKEUP,
                nextTriggerMillis = nextSlot
            )
        } else {
            // Ya se actualizó una vez durante este bloqueo -> no gastar recursos ni seguir rotando.
            ActionPlan(
                shouldRotatePhoto = false,
                newPreUpdatedWhileLocked = true,
                alarmKind = AlarmKind.NON_WAKEUP,
                nextTriggerMillis = nextSlot
            )
        }
    }

    /**
     * Evalúa qué hacer cuando el usuario desbloquea el celular (ACTION_USER_PRESENT) o interactúa con él
     * estando ya desbloqueado.
     */
    fun onDeviceUnlocked(
        state: State,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): ActionPlan {
        if (state.intervalMinutes <= 0) {
            return if (!state.hasPhoto) {
                ActionPlan(true, false, AlarmKind.NONE, 0L)
            } else {
                ActionPlan(false, false, AlarmKind.NONE, 0L)
            }
        }

        if (state.preUpdatedWhileLocked && state.hasPhoto) {
            // Ya hay una foto nueva que se preparó durante el bloqueo y el usuario recién la está viendo:
            // NO la cambiamos de golpe en su cara ni sumamos espera extra; solo aseguramos que el próximo
            // turno futuro quede armado como WAKEUP_EXACT.
            val targetTrigger = if (state.nextScheduledMillis > nowMillis + 2_000L) {
                state.nextScheduledMillis
            } else {
                computeNextTriggerMillis(
                    nowMillis = nowMillis,
                    intervalMinutes = state.intervalMinutes,
                    alignToClock = state.alignToClock,
                    isInitialSetup = false,
                    zone = zone
                )
            }
            return ActionPlan(
                shouldRotatePhoto = false,
                newPreUpdatedWhileLocked = false,
                alarmKind = AlarmKind.WAKEUP_EXACT,
                nextTriggerMillis = targetTrigger
            )
        }

        // No había foto pre-actualizada durante el bloqueo:
        return if (isDue(state, nowMillis, toleranceMs = 500L)) {
            val nextSlot = computeNextTriggerMillis(
                nowMillis = nowMillis,
                intervalMinutes = state.intervalMinutes,
                alignToClock = state.alignToClock,
                isInitialSetup = false,
                zone = zone
            )
            ActionPlan(
                shouldRotatePhoto = true,
                newPreUpdatedWhileLocked = false,
                alarmKind = AlarmKind.WAKEUP_EXACT,
                nextTriggerMillis = nextSlot
            )
        } else {
            val targetTrigger = if (state.nextScheduledMillis > nowMillis + 1_000L) {
                state.nextScheduledMillis
            } else {
                computeNextTriggerMillis(
                    nowMillis = nowMillis,
                    intervalMinutes = state.intervalMinutes,
                    alignToClock = state.alignToClock,
                    isInitialSetup = false,
                    zone = zone
                )
            }
            ActionPlan(
                shouldRotatePhoto = false,
                newPreUpdatedWhileLocked = false,
                alarmKind = AlarmKind.WAKEUP_EXACT,
                nextTriggerMillis = targetTrigger
            )
        }
    }
}
