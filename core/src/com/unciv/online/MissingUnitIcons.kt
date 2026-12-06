package com.unciv.online

import com.unciv.models.ruleset.unit.BaseUnit
import com.unciv.utils.Log

/**
 * Unciv Online: a unique unit whose own icon is not drawn yet borrows the icon of the unit it replaces (the Katyusha),
 * or of the unit named in [borrowedIcons] when it replaces nothing (empty now: all our extra units have icons).
 * Without it the game draws a filled square: the type icon fallback (`UnitTypeIcons/<type>`) exists only for some mods.
 * Used by [com.unciv.ui.images.ImageGetter.getUnitIcon] (unit flags, unit panel, notifications) and
 * [com.unciv.ui.images.PortraitUnit] (construction lists, Civilopedia).
 */
object MissingUnitIcons {
    /** Units already reported in the log, so the fallback is written once per unit and not on every redraw */
    private val reported = HashSet<String>()

    /**
     * Our extra units that replace nothing, to the unit whose icon they borrow while their own is missing.
     * Empty since packs 3-5 got their icons: add an entry for a new extra unit until its icon is drawn.
     */
    private val borrowedIcons = mapOf<String, String>()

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
