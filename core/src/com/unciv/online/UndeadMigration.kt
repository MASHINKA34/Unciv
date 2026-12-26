package com.unciv.online

import com.unciv.logic.GameInfo
import com.unciv.utils.Log

/** Before unit transients and queue validation. No unit creation, combat or resource payments. */
object UndeadMigration {
    fun apply(game: GameInfo) {
        if (game.ruleset.units[Gravediggers.NAME]?.uniqueTo != "Undead") return
        val owners = game.civilizations.filter { it.nation.name == "Undead" }
        if (owners.isEmpty()) return
        val replacements = game.ruleset.units.values.filter { it.uniqueTo == "Undead" && it.replaces in
            setOf("Worker", "Archer", "Composite Bowman", "Crossbowman", "Gatling Gun", "Machine Gun",
                "Catapult", "Trebuchet", "Cannon", "Artillery", "Rocket Artillery",
                "Warrior", "Swordsman", "Longswordsman", "Musketman", "Rifleman", "Great War Infantry",
                "Infantry", "Mechanized Infantry", "Knight", "Cavalry", "Landship", "Tank", "Modern Armor",
                "Giant Death Robot", "Bomber", "Stealth Bomber")
        }.associate { it.replaces!! to it.name }
        val ownerIds = owners.mapTo(hashSetOf()) { it.civID }
        var changed = 0
        for (tile in game.tileMap.tileList) for (unit in tile.getUnits()) {
            if (unit.owner !in ownerIds) continue
            val original = game.ruleset.units[unit.name] ?: continue
            if (original.uniqueTo != null && original.uniqueTo != "Undead") continue
            val tier = unit.equipmentTier
            val archer = unit.name == "Crypt Spider" || unit.name in UndeadUnits.archers ||
                unit.name in setOf("Archer", "Composite Bowman", "Crossbowman", "Gatling Gun", "Machine Gun")
            if (unit.name == "Crypt Spider") unit.statusMap.remove(Plastuns.REVEALED)
            val target = when {
                tier == null -> replacements[unit.name]
                archer && tier == "Mechanized Infantry" -> "Bone Battery"
                archer && tier in setOf("Composite Bowman", "Crossbowman", "Gatling Gun", "Machine Gun") -> replacements[tier]
                original.unitType == "Siege" && tier in setOf("Trebuchet", "Cannon", "Artillery", "Rocket Artillery") -> replacements[tier]
                original.unitType in setOf("Sword", "Gunpowder") &&
                    tier in setOf("Swordsman", "Longswordsman", "Musketman", "Rifleman",
                        "Great War Infantry", "Infantry", "Mechanized Infantry") -> replacements[tier]
                original.unitType in setOf("Mounted", "Armored") &&
                    tier in setOf("Cavalry", "Landship", "Tank", "Modern Armor", "Giant Death Robot") -> replacements[tier]
                original.unitType == "Bomber" && tier == "Stealth Bomber" -> replacements[tier]
                else -> null
            } ?: continue
            if (game.ruleset.units[target]?.uniqueTo != "Undead") continue
            unit.equipmentTier = null
            Log.debug(OnlineLogTags.undead, "Turn %d, %s: restoring %s id=%d as %s",
                game.turns, unit.owner, unit.name, unit.id, target)
            unit.name = target
            changed++
        }
        for (owner in owners) for (city in owner.cities) {
            city.cityConstructions.restoreUnitNames(replacements)
            val center = game.tileMap.tileList.firstOrNull { it.position == city.location.toHexCoord() }
            val worker = center?.civilianUnit ?: continue
            if (worker.owner == owner.civID && worker.name == Gravediggers.NAME &&
                worker.productionCityId == null && ProductionWorkers.isWorkingOnProduction(worker))
                worker.productionCityId = city.id
        }
        if (changed > 0) Log.info(OnlineLogTags.undead, "Turn %d: restored %d national units", game.turns, changed)
    }
}
