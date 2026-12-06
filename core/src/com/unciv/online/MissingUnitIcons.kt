package com.unciv.online

import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log

/**
 * Unciv Online: a unique unit whose own icon is not drawn yet (the Katyusha) borrows the icon of the unit it replaces.
 * Without it the game draws a filled square: the type icon fallback (`UnitTypeIcons/<type>`) exists only for some mods.
 * Used by [com.unciv.ui.images.ImageGetter.getUnitIcon] (unit flags, unit panel, notifications) and
 * [com.unciv.ui.images.PortraitUnit] (construction lists, Civilopedia).
 */
object MissingUnitIcons {
    /** Units already reported in the log, so the fallback is written once per unit and not on every redraw */
    private val reported = HashSet<String>()

    /**
     * Path of the replaced unit's icon to draw for [unit], or null when [unit] replaces nothing or the replaced unit
     * has no icon either. Call it only when `UnitIcons/<unit>` itself is missing.
     */
    fun getReplacedUnitIconPath(unit: BaseUnit, imageExists: (String) -> Boolean): String? {
        val replaced = unit.replaces ?: return null
        val path = "UnitIcons/$replaced"
        if (!imageExists(path)) {
            reportOnce(unit.name) {
                Log.warn(OnlineServer.tag, "Icon UnitIcons/%s is missing and the replaced unit %s has no icon either, a placeholder is drawn",
                    unit.name, replaced)
            }
            return null
        }
        reportOnce(unit.name) {
            Log.info(OnlineServer.tag, "Icon UnitIcons/%s is missing, %s is drawn with the icon of the replaced unit (%s)",
                unit.name, unit.name, path)
        }
        return path
    }

    private fun reportOnce(unitName: String, write: () -> Unit) {
        val isFirst = synchronized(reported) { reported.add(unitName) }
        if (isFirst) write()
    }
}
