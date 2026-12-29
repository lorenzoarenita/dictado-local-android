package dev.dictadolocal.android

import android.app.Activity
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.dictadolocal.android.core.AppConfig
import dev.dictadolocal.android.ui.MainActivity
import dev.dictadolocal.android.ui.OnboardingActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Tests reales de flujo de Activities (dumpsys activity activities) y persistencia de Ajustes:
 * - Entrar a Permisos (OnboardingActivity) y pulsar Continuar 3 veces seguidas NO debe
 *   apilar múltiples instancias de MainActivity en la tarea.
 * - Cambiar un ajuste tras cambiar forceShowBubble fuera de Ajustes (QuickTileService)
 *   NO debe sobrescribir forceShowBubble en config.json; Ajustes debe ofrecer interruptor
 *   de burbuja forzada y respetar retención = 7 días.
 */
@RunWith(AndroidJUnit4::class)
class UiStackAndConfigAuditTest {

    private fun collectViews(root: View, out: MutableList<View>) {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectViews(root.getChildAt(i), out)
            }
        }
    }

    /**
     * Auditoría M3 H6 #1:
     * Abrir MainActivity -> abrir Permisos (OnboardingActivity) -> pulsar "Continuar",
     * repetido 3 veces, comprobando las ActivityRecord reales en `dumpsys activity activities`.
     */
    @Test
    fun openPermissionsAndContinueRepeatedly_doesNotStackMainActivityInstances() {
        val ctx = DeviceTestUtils.targetContext
        val prevCfg = AppConfig.load(ctx)
        try {
            AppConfig.save(ctx, prevCfg.copy(onboardingDone = true, forceShowBubble = false), notifyService = false)

            // Lanzar MainActivity limpia en una tarea nueva
            val startMain = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            ctx.startActivity(startMain)
            assertTrue(
                "MainActivity debe estar activa en dumpsys activity activities",
                DeviceTestUtils.waitUntil(4_000L) {
                    DeviceTestUtils.countActivitiesInDumpsys("MainActivity") >= 1
                }
            )

            // Repetir 3 veces: desde MainActivity abrir OnboardingActivity ("Permisos") y pulsar "Continuar"
            repeat(3) { cycle ->
                val openPerms = Intent(ctx, OnboardingActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(openPerms)
                assertTrue(
                    "OnboardingActivity debe abrirse en el ciclo $cycle",
                    DeviceTestUtils.waitUntil(4_000L) {
                        DeviceTestUtils.countActivitiesInDumpsys("OnboardingActivity") >= 1
                    }
                )
                Thread.sleep(300L)

                // Pulsar el botón real "Continuar" de OnboardingActivity mediante ActivityThread
                val onboarding = findResumedActivity(OnboardingActivity::class.java)
                    ?: throw AssertionError("No se encontró OnboardingActivity en primer plano (ciclo $cycle)")
                DeviceTestUtils.runOnMainSync {
                    val all = ArrayList<View>()
                    collectViews(onboarding.window.decorView, all)
                    val btn = all.filterIsInstance<Button>().firstOrNull { it.text.toString() == "Continuar" }
                        ?: throw AssertionError("Botón 'Continuar' no encontrado en OnboardingActivity")
                    btn.performClick()
                }
                assertTrue(
                    "OnboardingActivity debería cerrarse tras pulsar Continuar (ciclo $cycle)",
                    DeviceTestUtils.waitUntil(4_000L) {
                        DeviceTestUtils.countActivitiesInDumpsys("OnboardingActivity") == 0
                    }
                )
                Thread.sleep(250L)
            }

            val mainCount = DeviceTestUtils.countActivitiesInDumpsys("MainActivity")
            assertEquals(
                "APILAMIENTO DE ACTIVIDADES: dumpsys activity activities muestra $mainCount instancias de MainActivity tras entrar/salir 3 veces de Permisos",
                1,
                mainCount
            )
        } finally {
            DeviceTestUtils.shell("input keyevent KEYCODE_HOME")
            AppConfig.save(ctx, prevCfg, notifyService = false)
        }
    }

    /**
     * Auditorías M2 H9 y M3 H6 #2:
     * 1) Con Ajustes abierto, apagar forceShowBubble en disco (como hace QuickTileService) y
     *    tocar otro ajuste (Vibración háptica) NO debe restaurar forceShowBubble=true en config.json.
     * 2) Ajustes debe ofrecer un interruptor para controlar forceShowBubble.
     * 3) Con retentionDays=7, el spinner de Retención debe mostrar "7 días" (no "30 días").
     */
    @Test
    fun settingsDoesNotClobberForceShowBubble_exposesToggle_andShows7DayRetention() {
        val ctx = DeviceTestUtils.targetContext
        val prevCfg = AppConfig.load(ctx)
        try {
            AppConfig.save(
                ctx,
                prevCfg.copy(
                    onboardingDone = true,
                    forceShowBubble = true,
                    retentionDays = 7,
                    hapticsEnabled = true,
                ),
                notifyService = false
            )

            val intent = Intent(ctx, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
            }
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                var hasForceBubbleToggle = false
                var retentionSelectedText = ""

                scenario.onActivity { activity ->
                    val all = ArrayList<View>()
                    collectViews(activity.window.decorView, all)

                    hasForceBubbleToggle = all.filterIsInstance<TextView>()
                        .any { it.text.toString().contains("Mostrar burbuja siempre", ignoreCase = true) }

                    // Localizar el spinner de Retención buscando la opción "7 días"
                    val retSpinner = all.filterIsInstance<Spinner>().firstOrNull { sp ->
                        (0 until sp.count).any { idx -> sp.getItemAtPosition(idx)?.toString() == "7 días" }
                    }
                    assertNotNull("Spinner de Retención no encontrado en Ajustes", retSpinner)
                    retentionSelectedText = retSpinner!!.selectedItem?.toString().orEmpty()

                    // Simular que QuickTileService apaga forceShowBubble en config.json mientras Ajustes está abierto
                    val latest = AppConfig.load(activity)
                    AppConfig.save(activity, latest.copy(forceShowBubble = false), notifyService = false)

                    // Tocar otro interruptor en la vista de Ajustes ya construida ("Vibración háptica")
                    val hapticRow = all.filterIsInstance<ViewGroup>().firstOrNull { vg ->
                        (0 until vg.childCount).any { c ->
                            val child = vg.getChildAt(c)
                            val sub = ArrayList<View>().also { collectViews(child, it) }
                            sub.filterIsInstance<TextView>().any { it.text.toString() == "Vibración háptica" }
                        } && (0 until vg.childCount).any { c -> vg.getChildAt(c) is Switch }
                    }
                    assertNotNull("Fila 'Vibración háptica' no encontrada en Ajustes", hapticRow)
                    val sw = (0 until hapticRow!!.childCount)
                        .map { hapticRow.getChildAt(it) }
                        .filterIsInstance<Switch>()
                        .first()
                    sw.isChecked = !sw.isChecked
                }

                // Leer config.json REAL del disco tras el cambio
                val savedOnDisk = AppConfig.load(ctx)
                assertFalse(
                    "SOBRESCRITURA DE CONFIG: tocar otro ajuste restauró forceShowBubble=true en config.json",
                    savedOnDisk.forceShowBubble
                )
                assertTrue(
                    "Ajustes no ofrece control para desactivar forceShowBubble ('Mostrar burbuja siempre')",
                    hasForceBubbleToggle
                )
                assertEquals(
                    "Con retentionDays=7, el spinner de Retención mostró '$retentionSelectedText' en vez de '7 días'",
                    "7 días",
                    retentionSelectedText
                )
            }
        } finally {
            AppConfig.save(ctx, prevCfg, notifyService = true)
        }
    }

    @Suppress("UNCHECKED_CAST", "PrivateApi", "DiscouragedPrivateApi")
    private fun <T : Activity> findResumedActivity(clazz: Class<T>): T? {
        val atClass = Class.forName("android.app.ActivityThread")
        val currentAt = atClass.getDeclaredMethod("currentActivityThread").apply { isAccessible = true }.invoke(null)
            ?: return null
        val activitiesField = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = activitiesField.get(currentAt) as? Map<*, *> ?: return null
        for (record in map.values) {
            if (record == null) continue
            val actField = record.javaClass.getDeclaredField("activity").apply { isAccessible = true }
            val act = actField.get(record)
            if (clazz.isInstance(act) && !(act as Activity).isFinishing) {
                return clazz.cast(act)
            }
        }
        return null
    }
}
