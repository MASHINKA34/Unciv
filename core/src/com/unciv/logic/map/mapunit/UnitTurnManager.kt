package com.unciv.logic.map.mapunit

import com.unciv.logic.automation.Timers.Companion.timeThis
import com.unciv.logic.civilization.*
import com.unciv.models.ruleset.unique.UniqueTriggerActivation
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.online.MissileDefense
import com.unciv.online.OnlineLogTags
import com.unciv.online.ProductionWorkers
import com.unciv.online.RecoveryProtocol
import com.unciv.online.SovietUnits
import com.unciv.online.Swarms
import com.unciv.online.UnitExercises
import com.unciv.utils.Log

class UnitTurnManager(val unit: MapUnit) {

    fun endTurn() {
        unit.movement.clearPathfindingCache()

        for (unique in unit.getTriggeredUniques(UniqueType.TriggerUponTurnEnd))
            UniqueTriggerActivation.triggerUnique(unique, unit)

        if (unit.name == com.unciv.online.Gravediggers.NAME)
            com.unciv.online.Gravediggers.endTurn(unit)
        else if (unit.hasMovement()
                && unit.getTile().improvementInProgress != null
                && unit.canBuildImprovement(unit.getTile().getTileImprovementInProgress()!!)
        ) {
            val tile = unit.getTile()
            if (tile.doWorkerTurn(unit))
                tile.getCity()?.shouldReassignPopulation = true
        }

        if (!unit.hasUnitMovedThisTurn()
            && (unit.isFortified() || (unit.isGuarding() && unit.canFortify()))
            && unit.turnsFortified < 2) {
            unit.turnsFortified++
        }
        if (!unit.isFortified() && !unit.isGuarding())
            unit.turnsFortified = 0

        // Unciv Online, stage 4: exercising units lose HP and gain XP instead of healing
        val exercised = UnitExercises.endTurn(unit)
        var healed = 0
        if (!exercised && ((!unit.hasUnitMovedThisTurn() && unit.attacksThisTurn == 0) || unit.hasUnique(UniqueType.HealsEvenAfterAction)))
            healed = healUnit()
        // Unciv Online, stage 8: the Recovery Protocol heals units that got no normal healing (moved, attacked,
        // or a tile without healing), then the best swarm around repairs vehicles - neither during exercises
        if (!exercised) {
            if (healed == 0) RecoveryProtocol.healWithoutRest(unit)
            Swarms.repair(unit)
            com.unciv.online.Packs.healMembers(unit) { healUnit() } // Unciv Online, stage 9: every member of a pack heals on its own
        }

        if (unit.isPreparingParadrop() || unit.isPreparingAirSweep())
            unit.action = null

        if (unit.hasUnique(UniqueType.ReligiousUnit)
                && unit.getTile().getOwner() != null
                && !unit.getTile().getOwner()!!.isCityState
                && !unit.civ.diplomacyFunctions.canPassThroughTiles(unit.getTile().getOwner()!!)
        ) {
            val lostReligiousStrength =
                unit.getMatchingUniques(UniqueType.CanEnterForeignTilesButLosesReligiousStrength)
                    .minOfOrNull { it.params[0].toInt() }
            if (lostReligiousStrength != null)
                unit.religiousStrengthLost += lostReligiousStrength
            if (unit.religiousStrengthLost >= unit.baseUnit.religiousStrength) {
                unit.civ.addNotification("Your [${unit.name}] lost its faith after spending too long inside enemy territory!",
                    unit.getTile().position, NotificationCategory.Units, unit.name)
                unit.destroy()
            }
        }

        doCitadelDamage()
        com.unciv.online.UndeadUnits.stench(unit) // Unciv Online, stage 9: the stench of an Abomination next to an enemy unit
        doTerrainDamage()
        com.unciv.online.SovietUnits.endTurn(unit) // Unciv Online, pack 5: the position of the ZiS-3

        unit.addMovementMemory()

        for (unique in unit.getTriggeredUniques(UniqueType.TriggerUponEndingTurnInTile)
                { unit.getTile().matchesFilter(it.params[0], unit.civ) })
            UniqueTriggerActivation.triggerUnique(unique, unit)
    }


    /** @return the healing amount applied, 0 if the unit cannot heal here (Unciv Online, stage 8: for the Recovery Protocol) */
    private fun healUnit(): Int {
        // Unciv Online, pack 5: scorched earth, grenade and high-explosive shell block or halve healing
        val amountToHealBy = com.unciv.online.HealingBlocks.adjust(unit, unit.getHealAmountForCurrentTile(), "normal healing")
        if (amountToHealBy == 0) return 0

        val before = unit.health
        unit.healBy(amountToHealBy)
        SovietUnits.officerBonus(unit)?.let {
            Log.info(OnlineLogTags.soviet, "Turn %d, %s: %s (id %d) at %s healed with officer bonus +%d%%, HP %d -> %d",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, it.support, before, unit.health)
        }
        com.unciv.online.Blight.logOwnHealing(unit, amountToHealBy) // Unciv Online, stage 9
        return amountToHealBy
    }


    private fun doCitadelDamage() {
        // Check for Citadel damage - note: 'Damage does not stack with other Citadels'
        val (citadelTile, damage) = unit.currentTile.neighbors
            .filter {
                it.getOwner() != null &&
                    it.getUnpillagedImprovement() != null &&
                    unit.civ.isAtWarWith(it.getOwner()!!)
            }.map { tile ->
                tile to tile.tileImprovement!!.getMatchingUniques(UniqueType.DamagesAdjacentEnemyUnits, tile.stateThisTile)
                    .sumOf { it.params[0].toInt() }
            }.maxByOrNull { it.second }
            ?: return
        if (damage == 0) return
        // Unciv Online, stage 9: a citadel hits every member of a pack
        com.unciv.online.Packs.takeAreaDamage(unit, damage, "citadel at ${citadelTile.position}", citadelTile.getOwner())
        val improvementName = citadelTile.improvement!!  // guarded by `getUnpillagedImprovement() != null` above
        val improvementIcon = "ImprovementIcons/$improvementName"
        val locations = LocationAction(citadelTile.position, unit.currentTile.position)
        if (unit.health <= 0) {
            unit.civ.addNotification(
                "An enemy [$improvementName] has destroyed our [${unit.name}]",
                locations,
                NotificationCategory.War,
                improvementIcon, NotificationIcon.Death, unit.name
            )
            citadelTile.getOwner()?.addNotification(
                "Your [$improvementName] has destroyed an enemy [${unit.name}]",
                locations,
                NotificationCategory.War,
                improvementIcon, NotificationIcon.Death, unit.name
            )
            unit.destroy()
        } else {
            unit.civ.addNotification(
                "An enemy [$improvementName] has attacked our [${unit.name}] ([-$damage] HP)",
                locations,
                NotificationCategory.War,
                improvementIcon, NotificationIcon.War, unit.name
            )
            citadelTile.getOwner()?.addNotification(
                "Your [$improvementName] has attacked an enemy [${unit.name}] ([-$damage] HP)",
                locations,
                NotificationCategory.War,
                improvementIcon, NotificationIcon.War, unit.name
            )
        }
    }


    private fun doTerrainDamage() {
        val tileDamage = unit.getDamageFromTerrain()
        if (tileDamage == 0) return

        com.unciv.online.Packs.takeAreaDamage(unit, tileDamage, "terrain damage") // Unciv Online, stage 9: every member of a pack

        if (unit.isDestroyed) {
            unit.civ.addNotification(
                "Our [${unit.name}] took [$tileDamage] tile damage and was destroyed",
                unit.currentTile.position,
                NotificationCategory.Units,
                unit.name,
                NotificationIcon.Death
            )
        } else unit.civ.addNotification(
            "Our [${unit.name}] took [$tileDamage] tile damage",
            MapUnitAction(unit),
            NotificationCategory.Units,
            unit.name
        )
    }


    fun startTurn():Unit = timeThis("UnitTurnManager.startTurn") {
        unit.movement.clearPathfindingCache()
        val previousBonus = unit.officerMovementPercent
        val bonus = SovietUnits.officerBonus(unit)
        unit.officerMovementPercent = bonus?.support ?: 0
        unit.currentMovement = unit.getTurnMovement()
        if (previousBonus != 0 || bonus != null)
            Log.info(OnlineLogTags.soviet, "Turn %d, %s: %s (id %d) at %s officer bonus: damage +%d%%, defense/healing +%d%%, movement bonus %d%% -> %d%%, starts with %.1f",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, bonus?.damage ?: 0,
                bonus?.support ?: 0, previousBonus, unit.officerMovementPercent, unit.currentMovement)
        if (unit.isEmbarked() && MissileDefense.isAbm(unit))
            Log.info(OnlineLogTags.nuclear, "Turn %d, %s: embarked %s (id %d) at %s starts with %.1f movement",
                unit.civ.gameInfo.turns, unit.civ.civID, unit.name, unit.id, unit.getTile().position, unit.currentMovement)
        unit.attacksThisTurn = 0
        unit.secondShot = 0
        unit.freePillagesUsed = 0 // Unciv Online, pack 2: free pillages of the Diversant
        com.unciv.online.Packs.startTurn(unit) // Unciv Online, stage 9: every member of a pack may attack again
        unit.due = true

        for (unique in unit.getTriggeredUniques(UniqueType.TriggerUponTurnStart))
            UniqueTriggerActivation.triggerUnique(unique, unit)

        // Wake sleeping units if there's an enemy in vision range:
        // Military units always but civilians only if not protected.
        if (unit.isSleeping() && (unit.isMilitary() || (unit.currentTile.militaryUnit == null && !unit.currentTile.isCityCenter())) &&
                unit.currentTile.getTilesInDistance(3).any {
                    it.militaryUnit != null && it in unit.civ.viewableTiles && it.militaryUnit!!.civ.isAtWarWith(unit.civ)
                }
        )  unit.action = null

        if (unit.action != null && unit.health > 99 && unit.isActionUntilHealed()) {
            unit.action = null // wake up when healed
            unit.civ.addNotification("[${unit.shortDisplayName()}] has fully healed",
                MapUnitAction(unit), NotificationCategory.Units, unit.name)
        }

        val tileOwner = unit.getTile().getOwner()
        if (tileOwner != null
                && !unit.cache.canEnterForeignTerrain
                && !unit.civ.diplomacyFunctions.canPassThroughTiles(tileOwner)
                && !tileOwner.isCityState
        ) // if an enemy city expanded onto this tile while I was in it
            unit.movement.teleportToClosestMoveableTile()

        // Unciv Online, stage 4: exercises and work on production need the unit to still be where they may happen
        UnitExercises.checkAtTurnStart(unit)
        ProductionWorkers.checkAtTurnStart(unit)
        com.unciv.online.Mines.startTurn(unit) // Unciv Online, stage 6: sappers restock in own cities
        com.unciv.online.SovietUnits.startTurn(unit) // Unciv Online, pack 5: the grenade of the Guards recharges in own territory
        com.unciv.online.UndeadUnits.startTurn(unit) // Unciv Online, stage 9: poison, frost, the aura of the Death Knight

        unit.addMovementMemory()
        unit.attacksSinceTurnStart.clear()
        
        for (status in unit.statusMap.values.toList()){
            status.turnsLeft--
            if (status.turnsLeft <= 0) unit.removeStatus(status.name)
        }
        unit.updateUniques()
    }
}
