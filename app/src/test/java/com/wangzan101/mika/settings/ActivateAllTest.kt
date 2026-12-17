package com.wangzan101.mika.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivateAllTest {
    private val ready = ActivateStatus(
        sdkInt = 26,
        accessibility = AccessibilityState.On,
        notificationsEnabled = true,
        postNotificationsGranted = true,
        capsuleModeOn = true,
        canDrawOverlays = false,
        batteryIgnoringOptimizations = true,
        batteryRestricted = false,
        emui = true,
        locationGrant = LocationGrant.Fine,
        locationServicesOn = true,
        microphoneGranted = true,
        canInstallPackages = true,
    )

    private fun state(s: ActivateStatus, item: ActivateItem) =
        ActivateAll.rows(s).first { it.item == item }.state

    /** Honor Android 8 com tudo activo: a cápsula não precisa de canDrawOverlays. */
    @Test
    fun allOnCountsSevenOfSevenAndEmuiStaysOut() {
        val rows = ActivateAll.rows(ready)
        assertEquals(8, rows.size)
        assertEquals(7 to 7, ActivateAll.summary(rows))
        assertEquals(ActivateState.Unknown, state(ready, ActivateItem.EmuiAutostart))
        assertEquals(ActivateState.On, state(ready, ActivateItem.Capsule))
        assertFalse(ActivateAll.essentialMissing(ready))
    }

    @Test
    fun nonEmuiHasNoAutostartRow() {
        val rows = ActivateAll.rows(ready.copy(emui = false))
        assertEquals(7, rows.size)
        assertTrue(rows.none { it.item == ActivateItem.EmuiAutostart })
    }

    @Test
    fun accessibilityOffIsEssentialAndCapsuleFollows() {
        val s = ready.copy(accessibility = AccessibilityState.Off)
        assertEquals(ActivateState.Off, state(s, ActivateItem.Accessibility))
        assertEquals(ActivateState.Off, state(s, ActivateItem.Capsule))
        assertTrue(ActivateAll.essentialMissing(s))
        assertEquals(5 to 7, ActivateAll.summary(ActivateAll.rows(s)))
    }

    /** Instalar pacotes é verificável: desligado conta no total, mas não é essencial. */
    @Test
    fun installPackagesOffCountsButIsNotEssential() {
        val s = ready.copy(canInstallPackages = false)
        assertEquals(ActivateState.Off, state(s, ActivateItem.InstallPackages))
        assertEquals(6 to 7, ActivateAll.summary(ActivateAll.rows(s)))
        assertFalse(ActivateAll.essentialMissing(s))
    }

    /** Ligado nas definições mas serviço parado não conta como activo. */
    @Test
    fun enabledNotRunningIsPartlyNotOn() {
        val s = ready.copy(accessibility = AccessibilityState.EnabledNotRunning)
        assertEquals(ActivateState.Partly, state(s, ActivateItem.Accessibility))
        assertEquals(ActivateState.Off, state(s, ActivateItem.Capsule))
        assertTrue(ActivateAll.essentialMissing(s))
    }

    @Test
    fun capsuleModeOffIsPartly() {
        val s = ready.copy(capsuleModeOn = false)
        assertEquals(ActivateState.Partly, state(s, ActivateItem.Capsule))
        assertFalse(ActivateAll.essentialMissing(s))
    }

    /** API 26–32: sem permissão runtime, só o interruptor de notificações conta. */
    @Test
    fun notificationsNeedSwitchAndRuntimeGrant() {
        assertEquals(
            ActivateState.Off,
            state(ready.copy(notificationsEnabled = false), ActivateItem.Notifications),
        )
        assertEquals(
            ActivateState.Off,
            state(ready.copy(sdkInt = 33, postNotificationsGranted = false), ActivateItem.Notifications),
        )
        assertTrue(ActivateAll.essentialMissing(ready.copy(notificationsEnabled = false)))
    }

    @Test
    fun batteryOptimizedIsPartlyRestrictedIsOff() {
        assertEquals(
            ActivateState.Partly,
            state(ready.copy(batteryIgnoringOptimizations = false), ActivateItem.Battery),
        )
        assertEquals(
            ActivateState.Off,
            state(ready.copy(batteryRestricted = true), ActivateItem.Battery),
        )
    }

    @Test
    fun locationNeedsPreciseGrantAndGpsOn() {
        assertEquals(
            ActivateState.Off,
            state(ready.copy(locationGrant = LocationGrant.None), ActivateItem.Location),
        )
        assertEquals(
            ActivateState.Partly,
            state(ready.copy(locationGrant = LocationGrant.Coarse), ActivateItem.Location),
        )
        assertEquals(
            ActivateState.Partly,
            state(ready.copy(locationServicesOn = false), ActivateItem.Location),
        )
    }

    @Test
    fun emuiDetection() {
        assertTrue(ActivateAll.isEmui("HUAWEI", "HONOR"))
        assertTrue(ActivateAll.isEmui("honor", null))
        assertFalse(ActivateAll.isEmui("samsung", "samsung"))
        assertFalse(ActivateAll.isEmui(null, null))
    }

    /** Shell honesto: sem Depuração sem fio antes do Android 11; helper só 12+. */
    @Test
    fun shellKindBySdk() {
        assertEquals(ShellKind.LegacyNoWirelessDebugging, ActivateAll.shellKind(26, shellRunning = false))
        assertEquals(ShellKind.LegacyNoWirelessDebugging, ActivateAll.shellKind(29, shellRunning = true))
        assertEquals(ShellKind.LegacyWirelessUnused, ActivateAll.shellKind(30, shellRunning = false))
        assertEquals(ShellKind.ModernNotRunning, ActivateAll.shellKind(31, shellRunning = false))
        assertEquals(ShellKind.ModernRunning, ActivateAll.shellKind(34, shellRunning = true))
    }
}
