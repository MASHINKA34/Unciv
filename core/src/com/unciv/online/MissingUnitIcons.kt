package com.unciv.online

import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log

/**
 * Unciv Online: a unique unit whose own icon is not drawn yet borrows the icon of the unit it replaces (the Katyusha),
 * or of the unit named in [borrowedIcons] when it replaces nothing (the Diversant).
 * Without it the game draws a filled square: the type icon fallback (`UnitTypeIcons/<type>`) exists only for some mods.
 * Used by [com.unciv.ui.images.ImageGetter.getUnitIcon] (unit flags, unit panel, notifications) and
 * [com.unciv.ui.images.PortraitUnit] (construction lists, Civilopedia).
 */
object MissingUnitIcons {
    /** Units already reported in the log, so the fallback is written once per unit and not on every redraw */
    private val reported = HashSet<String>()

    /** Our extra units that replace nothing, to the unit whose icon they borrow while their own is missing */
    private val borrowedIcons = mapOf(
        "Diversant" to "Paratrooper",
        // Pack 3, the Mechanites: weapon variants that cannot be built and replace nothing
        "Undying (Tesla)" to "Gatling Gun",
        "Prefect (Decay Blade)" to "Paratrooper",
        "Prefect (Particle Projector)" to "Paratrooper",
        // Pack 5: the extra Soviet units until they get their own icons
        "Guards Assault Infantry" to "Infantry",
        "Politruk" to "Great General",
        // Pack 4: the Soviet recon group until it gets its own icon
        "Plastuns" to "Scout",
    )

    /**
     * Path of the replaced (or borrowed, see [borrowedIcons]) unit's icon to draw for [unit], or null when there is none
     * or that unit has no icon either. Call it only when `UnitIcons/<unit>` itself is missing.
     */
    fun getReplacedUnitIconPath(unit: BaseUnit, imageExists: (String) -> Boolean): String? {
        val replaced = unit.replaces ?: borrowedIcons[unit.name] ?: return null
        val source = if (unit.replaces != null) "the replaced unit" else "the borrowed unit"
        val path = "UnitIcons/$replaced"
        if (!imageExists(path)) {
            reportOnce(unit.name) {
                Log.warn(OnlineServer.tag, "Icon UnitIcons/%s is missing and %s %s has no icon either, a placeholder is drawn",
                    unit.name, source, replaced)
            }
            return null
        }
        reportOnce(unit.name) {
            Log.info(OnlineServer.tag, "Icon UnitIcons/%s is missing, %s is drawn with the icon of %s (%s)",
                unit.name, unit.name, source, path)
        }
        return path
    }

    private fun reportOnce(unitName: String, write: () -> Unit) {
        val isFirst = synchronized(reported) { reported.add(unitName) }
        if (isFirst) write()
    }
}
