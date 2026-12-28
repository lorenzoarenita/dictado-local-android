package dev.dictadolocal.android.service

import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.dictadolocal.android.core.AppConfig

/**
 * Mosaico de Ajustes Rápidos (Quick Settings Tile) para forzar la burbuja visible
 * en aplicaciones que no exponen correctamente el foco de accesibilidad.
 */
class QuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile(AppConfig.load(applicationContext).forceShowBubble)
    }

    override fun onClick() {
        super.onClick()
        val current = AppConfig.load(applicationContext)
        val next = !current.forceShowBubble
        AppConfig.save(applicationContext, current.copy(forceShowBubble = next), notifyService = false)
        sendBroadcast(Intent(AppConfig.ACTION_TOGGLE_FORCE_BUBBLE).setPackage(packageName))
        syncTile(next)
    }

    private fun syncTile(active: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Dictado local"
        tile.subtitle = if (active) "Burbuja forzada" else "Automática"
        tile.updateTile()
    }
}
