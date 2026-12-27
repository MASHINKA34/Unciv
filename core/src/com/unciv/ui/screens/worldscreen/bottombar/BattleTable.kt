package com.unciv.ui.screens.worldscreen.bottombar

import com.unciv.view.getNukeBlastRadius
import com.unciv.view.isCivilian
import com.unciv.view.isNuclearWeapon
import com.unciv.view.isPreparingAirSweep
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.math.Interpolation
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.actions.Actions
import com.badlogic.gdx.scenes.scene2d.ui.Label
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.badlogic.gdx.utils.Align
import com.unciv.models.UncivSound
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.translations.tr
import com.unciv.online.UndeadUnits
import com.unciv.ui.audio.SoundPlayer
import com.unciv.ui.components.extensions.addBorderAllowOpacity
import com.unciv.ui.components.extensions.addRoundCloseButton
import com.unciv.ui.components.extensions.addSeparator
import com.unciv.ui.components.extensions.disable
import com.unciv.ui.components.extensions.setSize
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.widgets.AutoScrollPane
import com.unciv.ui.components.widgets.UnitIconGroup
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.worldscreen.UndoHandler.Companion.clearUndoCheckpoints
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.bottombar.BattleTableHelpers.battleAnimationDeferred
import com.unciv.ui.screens.worldscreen.bottombar.BattleTableHelpers.getHealthBar
import com.unciv.view.AttackableTileView
import com.unciv.view.CityCombatantView
import com.unciv.view.CombatantView
import com.unciv.view.MapUnitCombatantView
import com.unciv.view.MapUnitView
import com.unciv.view.TileView
import yairm210.purity.annotations.Readonly
import kotlin.math.max
import kotlin.math.roundToInt

class BattleTable(val worldScreen: WorldScreen) : Table() {

    init {
        isVisible = false
        skin = BaseScreen.skin
        background = BaseScreen.skinStrings.getUiBackground(
            "WorldScreen/BattleTable",
            tintColor = BaseScreen.skinStrings.skinConfig.baseColor.apply { a = 0.8f }
        )

        defaults().pad(5f)
        pad(5f)
        touchable = Touchable.enabled
    }

    private fun hide() {
        isVisible = false
        clear()
        pack()
    }

    fun update() {
        // Unciv Online, stage 4: a selected recon drone and a tile in its range - the scouting panel
        val reconDrone = tryGetReconDrone()
        if (reconDrone != null) {
            val selectedTileView = worldScreen.mapHolder.selectedTile ?: return hide()
            if (selectedTileView == reconDrone.getTile()) return hide()
            if (reconDrone.getTile().aerialDistanceTo(selectedTileView) > reconDrone.getRange()) return hide()
            simulateRecon(reconDrone, selectedTileView)
            return showTable()
        }

        // Unciv Online, stage 6: a selected sapper and its own or an adjacent tile - the mine panel
        val sapper = tryGetSapper()
        if (sapper != null) {
            val selectedTileView = worldScreen.mapHolder.selectedTile ?: return hide()
            if (sapper.getTile().aerialDistanceTo(selectedTileView) > 1) return hide()
            simulateMine(sapper, selectedTileView)
            return showTable()
        }

        val attackerUnitView = tryGetAttackerUnit()
        val attackerCityView = if (attackerUnitView == null) worldScreen.bottomUnitTable.selectedCity else null
        if (attackerUnitView == null && attackerCityView == null) return hide()

        if (attackerUnitView != null) {
            val attacker = attackerUnitView.asCombatant()
            if (attackerUnitView.firesVolley()) {
                // Unciv Online: Katyusha - a volley at the selected tile, visible or not
                val selectedTileView = worldScreen.mapHolder.selectedTile
                    ?: return hide() // no selected tile
                if (selectedTileView == attackerUnitView.getTile()) return hide()
                val preview = attackerUnitView.getVolleyPreview(selectedTileView) ?: return hide()
                // Keep the reason visible when switching a distant target to precision fire.
                if (preview.distance > maxOf(preview.maxDistance, attackerUnitView.getBaseUnit().range)) return hide()
                simulateVolley(attackerUnitView, selectedTileView, preview)
            } else if (attackerUnitView.firesShells()) {
                // Unciv Online: railway gun - fire a shell at the selected tile, visible or not
                val selectedTileView = worldScreen.mapHolder.selectedTile
                    ?: return hide() // no selected tile
                if (selectedTileView == attackerUnitView.getTile()) return hide()
                if (attackerUnitView.getTile().aerialDistanceTo(selectedTileView) > attackerUnitView.getRange()) return hide()
                simulateShellFire(attackerUnitView, selectedTileView)
            } else if (attackerUnitView.isNuclearWeapon()) {
                val selectedTileView = worldScreen.mapHolder.selectedTile
                    ?: return hide() // no selected tile
                if (selectedTileView == attackerUnitView.getTile()) return hide() // mayUseNuke would test this again, but not actually seeing the nuke-yourself table just by selecting the nuke is nicer
                simulateNuke(attacker, selectedTileView)
            } else if (attackerUnitView.isPreparingAirSweep()) {
                val selectedTileView = worldScreen.mapHolder.selectedTile
                    ?: return hide() // no selected tile
                simulateAirsweep(attacker, selectedTileView)
            } else {
                val defender = tryGetDefender() ?: return hide()
                // This seems inefficient as the tileToAttack is already known - but the method also calculates tileToAttackFrom
                val tileToAttackFromView = attackerUnitView.getAttackableEnemies()
                    .firstOrNull { it.getTileToAttack() == defender.getTile() }?.getTileToAttackFrom()
                    ?: attackerUnitView.getTile()
                simulateBattle(attacker, defender, tileToAttackFromView)
            }
        } else {
            val attacker = attackerCityView!!.asCombatant()
            val defender = tryGetDefender() ?: return hide()
            if (defender.isCity()) return hide()
            simulateBattle(attacker, defender, attacker.getTile())
        }

        showTable()
    }

    private fun showTable() {
        isVisible = true
        pack()

        // Limit height - will force the reduction down to the modifier ScrollPanes
        // Calculating a cell maxHeight for the ScrollPanes before the pack might be faster, but this is simpler
        // Use a larget padding on top (10f) to make sure the addRoundCloseButton isn't clipped
        if (height > stage.height - 15f) {
            height = stage.height - 15f
            validate()
        }

        addBorderAllowOpacity(2f, Color.WHITE)
        addRoundCloseButton(this) {
            isVisible = false
        }

        setPosition(stage.width / 2 - width / 2, 5f)
    }

    /** Unciv Online, stage 4: the selected unit if it is an own recon drone */
    @Readonly
    private fun tryGetReconDrone(): MapUnitView? {
        val unit = worldScreen.bottomUnitTable.selectedUnit ?: return null
        if (unit.tryGetMapUnitView() == null) return null
        return unit.takeIf { it.isReconDrone() }
    }

    /** Unciv Online, stage 4: "Scout" with a recon drone - the radius it reveals, the button or why it is grey */
    private fun simulateRecon(droneView: MapUnitView, targetTileView: TileView) {
        clear()
        val nameWrapper = Table()
        nameWrapper.add(UnitIconGroup(droneView, 25f)).padRight(5f)
        nameWrapper.add(droneView.displayName().toLabel(hideIcons = true))
        add(nameWrapper).row()
        add("Reveals a radius of [${droneView.getReconRadius()}] around the target for this and the next turn".toLabel(fontSize = 14)).row()
        addSeparator().pad(0f)
        row().pad(5f)

        val scoutButton = "Scout the area".toTextButton()
        val reason = if (!worldScreen.isPlayersTurn) "Available only in your turn" else droneView.getCannotScoutReason(targetTileView)
        if (reason != null) {
            add(reason.toLabel(Color.ORANGE, 14)).row()
            scoutButton.disable()
            scoutButton.label.color = Color.GRAY
        } else {
            scoutButton.onClick(UncivSound.Whoosh) {
                droneView.tryScout(targetTileView)
                worldScreen.mapHolder.removeUnitActionOverlay()
                worldScreen.shouldUpdate = true
                worldScreen.clearUndoCheckpoints()
            }
        }
        add(scoutButton)
        row()
    }

    /** Unciv Online, stage 6: the selected unit if it is an own sapper */
    @Readonly
    private fun tryGetSapper(): MapUnitView? {
        val unit = worldScreen.bottomUnitTable.selectedUnit ?: return null
        if (unit.tryGetMapUnitView() == null) return null
        return unit.takeIf { it.isSapper() }
    }

    /** Unciv Online, stage 6: the sapper's mines and the tile - "Remove the mine" if the tile has a visible one, else "Lay a mine",
     *  grey with the reason when it is not possible now */
    private fun simulateMine(sapperView: MapUnitView, targetTileView: TileView) {
        clear()
        val nameWrapper = Table()
        nameWrapper.add(UnitIconGroup(sapperView, 25f)).padRight(5f)
        nameWrapper.add(sapperView.displayName().toLabel(hideIcons = true))
        nameWrapper.add("Mines: [${sapperView.getMineStock()}/${sapperView.getMineCapacity()}]".toLabel()).padLeft(10f)
        add(nameWrapper).row()
        val mineOwner = targetTileView.getVisibleMineOwner()
        val tileText = when {
            mineOwner == null -> "No visible mine on this tile"
            mineOwner.civID == sapperView.civ().civID -> "Our mine is on this tile"
            else -> "A mine of [${mineOwner.civName}] is on this tile"
        }
        add(tileText.toLabel(fontSize = 14)).row()
        addSeparator().pad(0f)
        row().pad(5f)

        val removing = mineOwner != null
        val button = (if (removing) "Remove the mine" else "Lay a mine").toTextButton()
        val reason = when {
            !worldScreen.isPlayersTurn -> "Available only in your turn"
            removing -> sapperView.getCannotRemoveMineReason(targetTileView)
            else -> sapperView.getCannotLayMineReason(targetTileView)
        }
        if (reason != null) {
            add(reason.toLabel(Color.ORANGE, 14)).row()
            button.disable()
            button.label.color = Color.GRAY
        } else {
            button.onClick(UncivSound.Click) {
                if (removing) sapperView.tryRemoveMine(targetTileView) else sapperView.tryLayMine(targetTileView)
                worldScreen.mapHolder.removeUnitActionOverlay()
                worldScreen.shouldUpdate = true
                worldScreen.clearUndoCheckpoints()
            }
        }
        add(button)
        row()
    }

    /** The selected unit, if it's eligible to attack (purely cosmetic checks - hide the battle table otherwise). */
    @Readonly
    private fun tryGetAttackerUnit(): MapUnitView? {
        val unit = worldScreen.bottomUnitTable.selectedUnit ?: return null
        // A selected unit may have just changed owner (gifted, captured) - it is then no longer ours to attack with
        if (unit.tryGetMapUnitView() == null) return null
        if (unit.isCivilian() || unit.hasUnique(UniqueType.CannotAttack)) return null
        return unit
    }

    @Readonly
    private fun tryGetDefender(): CombatantView? {
        val selectedTileView = worldScreen.mapHolder.selectedTile ?: return null // no selected tile
        return tryGetDefenderAtTile(selectedTileView, false)
    }

    @Readonly
    private fun tryGetDefenderAtTile(selectedTileView: TileView, includeFriendly: Boolean): CombatantView? {
        val defenderView = selectedTileView.getCombatant() ?: return null // no visible combatant in tile
        val attackerCivView = worldScreen.selectedGameView.civView

        if (!includeFriendly && defenderView.getCivInfo() == attackerCivView)
            return null  // no enemy combatant in tile

        return defenderView
    }

    private fun getIcon(combatantView: CombatantView) =
        (combatantView as? MapUnitCombatantView)?.let { UnitIconGroup(it.getUnitView(), 25f) }
            ?: ImageGetter.getNationPortrait(combatantView.getCivInfo().getNation(), 25f)

    private val quarterScreen = worldScreen.stage.width / 4

    /**
     * Compact PC/Android header: nation/unit icon beside a two-line name stack.
     * Civ name sits above the unit/city name; when they match (typical city-state city),
     * only one line is shown to avoid wasting vertical space on small screens.
     */
    private fun createCombatantHeader(combatantView: CombatantView): Table {
        val civName = combatantView.getCivInfo().civName
        val combatantName = combatantView.getCombatantName()
        val names = Table()
        if (civName != combatantName) {
            names.add(
                civName.toLabel(Color.LIGHT_GRAY, fontSize = 14, hideIcons = true).apply { wrap = true }
            ).left().growX().row()
        }
        names.add(
            combatantName.toLabel(hideIcons = true).apply { wrap = true }
        ).left().growX()

        return Table().apply {
            add(getIcon(combatantView)).padRight(5f)
            add(names).left().growX().width(quarterScreen)
        }
    }

    private fun getModifierTable(key: String, value: Int) = Table().apply {
        val description = if (key.startsWith("vs "))
            ("vs [" + key.drop(3) + "]").tr()
        else key.tr()
        val percentage = (if (value > 0) "+" else "") + value + "%"
        val upOrDownLabel = if (value > 0f) "⬆".toLabel(Color.GREEN) // U+2B06 UPWARDS BLACK ARROW
        else "⬇".toLabel(Color.RED) // U+2B07 DOWNWARDS BLACK ARROW

        add(upOrDownLabel)
        val modifierLabel = "$percentage $description".toLabel(fontSize = 14).apply { wrap = true }
        add(modifierLabel).width(quarterScreen - upOrDownLabel.minWidth)
    }

    private fun createModifiersScroll(modifiers: Iterable<Table>, leftAligned: Boolean = false): ScrollPane {
        val wrapper = Table()
        wrapper.defaults().pad(2.5f)
        wrapper.top()
        for (modifier in modifiers) {
            val cell = wrapper.add(modifier)
            if (leftAligned) cell.left()
            cell.row()
        }
        return AutoScrollPane(wrapper, skin).apply {
            fadeScrollBars = false
            setScrollbarsVisible(true)
            setOverscroll(false, false)
            setScrollingDisabled(true, false)
        }
    }

    private fun simulateBattle(
        attacker: CombatantView, defender: CombatantView,
        tileToAttackFromView: TileView
    ) {
        clear()

        add(createCombatantHeader(attacker))
        add(createCombatantHeader(defender)).row()

        addSeparator().pad(0f)

        val attackIcon = if (attacker.isRanged()) Fonts.rangedStrength else Fonts.strength
        val defenceIcon =
            if (attacker.isRanged() && defender.isRanged() && !defender.isCity() && !(defender is MapUnitCombatantView && defender.getUnitView().isEmbarked()))
                Fonts.rangedStrength
            else Fonts.strength // use strength icon if attacker is melee, defender is melee, defender is a city, or defender is embarked
        add(attacker.getAttackingStrength(defender).tr() + attackIcon)
        add(defender.getDefendingStrength(attacker).tr() + defenceIcon).row()
        val fighter = (attacker as? MapUnitCombatantView)?.getUnitView()
        val target = (defender as? MapUnitCombatantView)?.getUnitView()
        val freezeChance = fighter?.getMatchingUniques(UniqueType.FreezesOnHit)?.maxOfOrNull { it.params[0].toInt() }
        val healing = fighter?.takeIf { it.name in UndeadUnits.infantry }?.getBaseUnit()
            ?.getMatchingUniques(UniqueType.HealsAfterKilling)?.firstOrNull()?.params?.get(0)
        val effect = when {
            fighter?.name in UndeadUnits.secondShotArchers && fighter?.attacksThisTurn == 0 ->
                "Second shot: [${UndeadUnits.SECOND_SHOT_CHANCE}]%"
            target == null -> if (fighter?.name == "Great Ice Serpent") "One citizen: [${UndeadUnits.CITIZEN_KILL_CHANCE}]%" else null
            fighter?.name == "Crypt Spider" -> "Web: 50% for one turn"
            fighter?.name == "Plague Cart" -> "No healing for one turn"
            fighter?.name in setOf("Plague Trebuchet", "Plague Cannon") -> "Poison 10 HP and no healing for [1] turns"
            fighter?.name == "Plague Mortar" -> "Poison 10 HP and no healing for [2] turns"
            freezeChance != null -> "Freeze: [$freezeChance]% for one turn"
            target.getBaseUnit().isCivilian() -> null
            healing != null && fighter.name == "Bone Golem" -> "Kill: +[$healing] HP and full movement"
            healing != null -> "Kill: +[$healing] HP"
            fighter?.name == "Reaper" -> "Execution: [${UndeadUnits.EXECUTION_CHANCE}]% against one fighter"
            else -> null
        }
        if (effect != null) add(effect.toLabel(fontSize = 14)).colspan(2).row()
        if (target?.name == "Bone Colossus") add("Summon a Skeleton: 30%".toLabel(fontSize = 14)).colspan(2).row()

        val attackerModifiers =
                attacker.getAttackModifiers(defender, tileToAttackFromView).map {
                    getModifierTable(it.key, it.value)
                }
        val defenderModifiers =
                if (!defender.isCity())
                    defender.getDefenceModifiers(attacker, tileToAttackFromView).map {
                        getModifierTable(it.key, it.value)
                    }
                else listOf()

        add(createModifiersScroll(attackerModifiers)).pad(0f).uniformX().fillY()
        add(createModifiersScroll(defenderModifiers)).pad(0f).uniformX().fillY().row()

        if (attackerModifiers.any() || defenderModifiers.any()) {
            addSeparator()
            val attackerStrength = attacker.getFinalAttackingStrength(defender, tileToAttackFromView).roundToInt()
            val defenderStrength = defender.getFinalDefendingStrength(attacker, tileToAttackFromView).roundToInt()
            add(attackerStrength.tr() + attackIcon)
            add(defenderStrength.tr() + defenceIcon).row()
        }

        val attackBonus = attacker.inquisitionDamageAgainst(defender)
        val counterBonus = if (attacker.isRanged() && !attacker.isAirUnit()) 0 else defender.inquisitionDamageAgainst(attacker)
        if (attackBonus > 0 || counterBonus > 0) {
            for (bonus in listOf(attackBonus, counterBonus)) {
                if (bonus > 0) add("Inquisition: [+$bonus]% damage".toLabel(fontSize = 16)).width(quarterScreen)
                else add()
            }
            row()
        }

        // from Battle.addXp(), check for can't gain more XP from Barbarians
        if (attacker is MapUnitCombatantView && attacker.getUnitView().hasReachedMaxXPFromBarbarians() && defender.getCivInfo().isBarbarian()) {
            add("Cannot gain more XP from Barbarians".toLabel(fontSize = 16).apply { wrap = true }).width(quarterScreen)
            row()
        }

        val defenderIsCivilian = defender is MapUnitCombatantView && defender.getUnitView().isCivilian()
        // Unciv Online (stage 9): a pack attacks with every member and defends with the next one when the front falls
        val packPreview = if (defenderIsCivilian) null else attacker.getPackBattlePreview(defender, tileToAttackFromView)
        if (!attacker.isRanged() &&
                (defenderIsCivilian || defender.isCity() && defender.isDefeated())) {
            add()
            val defeatedText = when {
                !defenderIsCivilian -> "Occupied!"
                com.unciv.online.Gravediggers.canConvert(target?.name, defender.getCivInfo().getNation().name,
                    attacker.getCivInfo().getNation().name) -> "Captured!"
                defender.hasUnique(UniqueType.Uncapturable) -> ""
                else -> "Captured!"
            }
            add(defeatedText.toLabel())
        } else if (packPreview != null) {
            addPackBattlePreview(packPreview)
        } else {
            var maxDamageToDefender = attacker.calculateDamageToDefender(defender, tileToAttackFromView, 1f)
            var minDamageToDefender = attacker.calculateDamageToDefender(defender, tileToAttackFromView, 0f)

            val maxDamageToAttacker = attacker.calculateDamageToAttacker(defender, tileToAttackFromView, 1f)
            val minDamageToAttacker = attacker.calculateDamageToAttacker(defender, tileToAttackFromView, 0f)

            if (!defender.isCity() && attacker is MapUnitCombatantView && attacker.hasUnique(UniqueType.ExtraRangedAttack)) {
                add("Will perform an extra ranged attack".toLabel(fontSize = 16).apply { wrap = true }).width(quarterScreen)
                row()

                val (maxExtraDamageToDefender, minExtraDamageToDefender) = attacker.getExtraRangedAttackBonusDamage(defender, tileToAttackFromView)
                maxDamageToDefender += maxExtraDamageToDefender
                minDamageToDefender += minExtraDamageToDefender
            }

            val attackerHealth = attacker.getHealth()
            val minRemainingLifeAttacker = max(attackerHealth-maxDamageToAttacker, 0)
            val maxRemainingLifeAttacker = max(attackerHealth-minDamageToAttacker, 0)

            val defenderHealth = defender.getHealth()
            val minRemainingLifeDefender = max(defenderHealth-maxDamageToDefender, 0)
            val maxRemainingLifeDefender = max(defenderHealth-minDamageToDefender, 0)

            add(getHealthBar(attacker.getMaxHealth(), attacker.getHealth(), maxRemainingLifeAttacker, minRemainingLifeAttacker))
            add(getHealthBar(defender.getMaxHealth(), defender.getHealth(), maxRemainingLifeDefender, minRemainingLifeDefender, true)).row()

            fun avg(vararg values: Int) = values.average().roundToInt()
            // Don't use original damage estimates - they're raw, before clamping to 0..max
            val avgDamageToDefender = avg(defenderHealth - minRemainingLifeDefender, defenderHealth - maxRemainingLifeDefender)
            val avgDamageToAttacker = avg(attackerHealth - minRemainingLifeAttacker, attackerHealth - maxRemainingLifeAttacker)

            if (minRemainingLifeAttacker == attackerHealth)
                add(attackerHealth.toLabel())
            else if (maxRemainingLifeAttacker == minRemainingLifeAttacker)
                add("$attackerHealth → $maxRemainingLifeAttacker ($avgDamageToAttacker)".toLabel()) // U+2192 RIGHTWARDS ARROW
            else
                add("$attackerHealth → $minRemainingLifeAttacker-$maxRemainingLifeAttacker (~$avgDamageToAttacker)".toLabel())

            if (minRemainingLifeDefender == maxRemainingLifeDefender) add("$defenderHealth → $maxRemainingLifeDefender ($avgDamageToDefender)".toLabel())
            else add("$defenderHealth → $minRemainingLifeDefender-$maxRemainingLifeDefender (~$avgDamageToDefender)".toLabel())
        }

        row().pad(5f)

        if (worldScreen.canChangeState) {
            val attackText: String = if (attacker.isCity()) "Bombard" else "Attack"
            val attackButton = attackText.toTextButton().apply { color = Color.RED }

            var attackableTileView: AttackableTileView? = null

            if (attacker.canAttack()) {
                when (attacker) {
                    is MapUnitCombatantView -> {
                        val unitView = attacker.getUnitView().tryGetMapUnitView()!!
                        attackableTileView = unitView
                            .getAttackableEnemies()
                            .firstOrNull { it.getTileToAttack() == defender.getTile() }
                    }
                    is CityCombatantView -> {
                        val cityView = attacker.getCityView()
                        val canBombard = cityView.getBombardableTiles().contains(defender.getTile())
                        if (canBombard) {
                            attackableTileView = attacker.buildBombardAttackableTile(defender.getTile(), defender)
                        }
                    }
                }
            }

            if (!worldScreen.isPlayersTurn || attackableTileView == null) {
                attackButton.disable()
                attackButton.label.color = Color.GRAY
            } else {
                attackButton.onClick(UncivSound.Silent) {  // onAttackButtonClicked will do the sound
                    onAttackButtonClicked(attacker, defender, attackableTileView)
                }
            }

            add(attackButton).colspan(2)
            // Unciv Online (pack 5): why a Soviet unit cannot attack - no crew, it moved, the target is too close
            val sovietReason = if (attackableTileView != null || attacker !is MapUnitCombatantView) null
                else attacker.getUnitView().tryGetMapUnitView()?.getSovietCannotAttackReason(defender.getTile())
            if (sovietReason != null) {
                row().pad(5f)
                add(sovietReason.toLabel(Color.GRAY, 14)).colspan(2)
            }
        }
    }

    /**
     * Unciv Online (stage 9): the health rows of a battle with a pack - the health of all units of each side, the units left
     * and the strikes of an attacking pack ([com.unciv.online.Packs.getBattlePreview]).
     */
    private fun addPackBattlePreview(preview: com.unciv.online.Packs.BattlePreview) {
        val attacker = preview.attacker
        val defender = preview.defender
        add(getHealthBar(attacker.maxHealth, attacker.health, attacker.maxRemaining, attacker.minRemaining))
        add(getHealthBar(defender.maxHealth, defender.health, defender.maxRemaining, defender.minRemaining, true)).row()

        fun healthText(side: com.unciv.online.Packs.SidePreview, showUnchanged: Boolean): String {
            val avgDamage = ((side.health - side.minRemaining) + (side.health - side.maxRemaining)) / 2f
            return when {
                side.minRemaining == side.health && !showUnchanged -> side.health.toString()
                side.minRemaining == side.maxRemaining -> "${side.health} → ${side.maxRemaining} (${avgDamage.roundToInt()})"
                else -> "${side.health} → ${side.minRemaining}-${side.maxRemaining} (~${avgDamage.roundToInt()})"
            }
        }
        add(healthText(attacker, false).toLabel())
        add(healthText(defender, true).toLabel()).row()

        fun unitsText(side: com.unciv.online.Packs.SidePreview): String {
            if (!side.isPack) return ""
            val left = if (side.minUnitsLeft == side.maxUnitsLeft) side.minUnitsLeft.toString() else "${side.minUnitsLeft}-${side.maxUnitsLeft}"
            val amount = if (side.minUnitsLeft == side.units && side.maxUnitsLeft == side.units) side.units.toString() else "${side.units} → $left"
            return "Units in the pack: [$amount]"
        }
        add(unitsText(attacker).toLabel(fontSize = 14))
        add(unitsText(defender).toLabel(fontSize = 14)).row()

        if (attacker.isPack) {
            val strikes = if (preview.minStrikes == preview.maxStrikes) preview.minStrikes.toString()
                else "${preview.minStrikes}-${preview.maxStrikes}"
            add("Strikes of the pack: [$strikes]".toLabel(fontSize = 14)).colspan(2)
        }
    }

    private fun onAttackButtonClicked(
        attacker: CombatantView,
        defender: CombatantView,
        attackableTileView: AttackableTileView
    ) {
        val canStillAttack = if (attacker is MapUnitCombatantView) attacker.getUnitView().tryGetMapUnitView()!!.tryMovePreparingAttack(attackableTileView) else true
        worldScreen.mapHolder.removeUnitActionOverlay() // the overlay was one of attacking
        // There was a direct worldScreen.update() call here, removing its 'private' but not the comment justifying the modifier.
        // My tests (desktop only) show the red-flash animations look just fine without.
        worldScreen.shouldUpdate = true
        worldScreen.clearUndoCheckpoints()
        //Gdx.graphics.requestRendering()  // Use this if immediate rendering is required

        if (!canStillAttack) return

        if (!SoundPlayer.play(UncivSound(attacker.getCombatantName())))
            SoundPlayer.play(attacker.getAttackSound())

        val (damageToDefender, damageToAttacker) = when (attacker) {
            is MapUnitCombatantView -> attacker.getUnitView().tryGetMapUnitView()!!.attackOrNuke(attackableTileView)
            is CityCombatantView -> attacker.getCityView().tryGetCityView()!!.tryBombard(attackableTileView)
        }

        worldScreen.battleAnimationDeferred(attacker, damageToAttacker, defender, damageToDefender)
        if (!attacker.canAttack()) hide()
    }


    private fun simulateNuke(attacker: MapUnitCombatantView, targetTileView: TileView) {
        val attackerView = attacker.getUnitView().tryGetMapUnitView()!!
        clear()

        add(createCombatantHeader(attacker))

        val canNuke = attackerView.mayUseNuke(targetTileView)

        val blastRadius = attackerView.getNukeBlastRadius()

        // Scrollable, so a huge blast radius can't push the NUKE button off-screen
        val defenderRows = targetTileView.getExploredTilesInDistance(blastRadius)
            .mapNotNull { tryGetDefenderAtTile(it, true) }
            .map { createCombatantHeader(it) }
            .toList()
        val defendersScroll = createModifiersScroll(defenderRows, leftAligned = true)
        // ScrollPane only counts its scrollbar in the preferred width once the bar is showing, which is decided
        // after the height clamp in update() - too late, the bar then eats into the rows. So reserve its width up front.
        val scrollbarWidth = max(defendersScroll.style.vScroll?.minWidth ?: 0f, defendersScroll.style.vScrollKnob?.minWidth ?: 0f)
        val rowsWidth = (defenderRows.maxOfOrNull { it.prefWidth } ?: 0f) + 5f // the 2.5f padding either side from createModifiersScroll
        add(defendersScroll).pad(0f).fillY().minWidth(rowsWidth + scrollbarWidth).row()

        addSeparator().pad(0f)
        row().pad(5f)

        val attackButton = "NUKE".toTextButton().apply { color = Color.RED }

        if (!worldScreen.isPlayersTurn || !attackerView.canAttack() || !canNuke) {
            attackButton.disable()
            attackButton.label.color = Color.GRAY
        } else {
            attackButton.onClick(attacker.getAttackSound()) {
                attackerView.tryNuke(targetTileView)

                val nukeCircle = ImageGetter.getCircle()
                nukeCircle.setSize(10f)
                nukeCircle.setOrigin(Align.center)
                nukeCircle.addAction(Actions.sequence(
                    Actions.fadeOut(0f),
                    Actions.parallel(
                        Actions.fadeIn(1f, Interpolation.pow2In),
                        Actions.scaleTo(200f, 200f, 1f, Interpolation.linear),
                    ),
                    Actions.delay(1f),
                    Actions.fadeOut(1f, Interpolation.pow2Out),
                    Actions.removeActor()
                    )
                )
                val targetTileGroup = worldScreen.mapHolder.tileGroups[targetTileView]!!
                nukeCircle.x = targetTileGroup.x
                nukeCircle.y = targetTileGroup.y
                worldScreen.mapHolder.addActorToTileGroupMap(nukeCircle)

                worldScreen.mapHolder.removeUnitActionOverlay() // the overlay was one of attacking
                worldScreen.shouldUpdate = true
            }
        }

        add(attackButton).colspan(2)
    }

    /** Unciv Online: one column per shell of a railway gun ([MapUnitView.firesShells]), with a fire button each */
    private fun simulateShellFire(attackerView: MapUnitView, targetTileView: TileView) {
        val attacker = attackerView.asCombatant()
        clear()

        val attackerHeader = createCombatantHeader(attacker)
        val options = attackerView.getShellFireOptions(targetTileView)
        attackerHeader.add(" ${attackerView.getLoadedShellCount()}/${attackerView.getShellCapacity()}".toLabel()).padLeft(5f)
        add(attackerHeader).colspan(options.size.coerceAtLeast(1)).row()
        if (!targetTileView.isVisible())
            add("The target is not visible: you will only learn how many targets were hit".toLabel(fontSize = 14))
                .colspan(options.size.coerceAtLeast(1)).row()

        addSeparator().pad(0f)
        row().pad(5f)

        for (option in options) {
            val column = Table()
            column.defaults().pad(2f)
            column.add("[${option.shellName}]: loaded [${option.loaded}]".toLabel(hideIcons = true)).row()
            column.add("Strength [${option.strength}], blast radius [${option.blastRadius}]".toLabel(fontSize = 14)).row()
            // Only enemies at war are hit, so only those are counted
            val visibleTargets = targetTileView.getExploredTilesInDistance(option.blastRadius)
                .count { it.isVisible() && attackerView.containsAttackableEnemy(it) }
            if (visibleTargets > 0)
                column.add("Visible targets: [$visibleTargets]".toLabel(fontSize = 14)).row()

            val fireButton = "Fire: [${option.shellName}]".toTextButton(hideIcons = true).apply { color = Color.RED }
            val reason = if (!worldScreen.isPlayersTurn) "Available only in your turn" else option.cannotFireReason
            if (reason != null) {
                column.add(reason.toLabel(Color.ORANGE, 14)).row()
                fireButton.disable()
                fireButton.label.color = Color.GRAY
            } else {
                fireButton.onClick(attacker.getAttackSound()) {
                    val result = attackerView.tryFireShell(targetTileView, option.shellName)
                    if (result != null) showShellBurst(targetTileView, option.blastRadius)
                    worldScreen.mapHolder.removeUnitActionOverlay()
                    worldScreen.shouldUpdate = true
                    worldScreen.clearUndoCheckpoints()
                }
            }
            column.add(fireButton)
            add(column).top().uniformX()
        }
        row()
    }

    /** Unciv Online: the volley of a Katyusha at the selected tile - distance, zone, visible targets, the fire button or why it is grey */
    private fun simulateVolley(attackerView: MapUnitView, targetTileView: TileView, preview: com.unciv.view.VolleyPreview) {
        val attacker = attackerView.asCombatant()
        clear()

        add(createCombatantHeader(attacker)).row()
        add("Volley: [${preview.rockets}] rockets of [${preview.damage}] damage on random tiles of the zone".toLabel(fontSize = 14)).row()
        if (attackerView.name == "Plague Rocket Artillery") {
            add("Units take 33 damage, cities take 30".toLabel(fontSize = 14)).row()
            add("Poison 10 HP and no healing for [2] turns".toLabel(fontSize = 14)).row()
        }
        add("Distance: [${preview.distance}] (from [${preview.minDistance}] to [${preview.maxDistance}])".toLabel(fontSize = 14)).row()
        if (preview.zone.isNotEmpty()) {
            add("Scatter zone: [${preview.shapeDescription}], [${preview.zone.size}] tiles".toLabel(fontSize = 14)).row()
            if (preview.visibleTargetTiles > 0)
                add("Tiles with visible targets: [${preview.visibleTargetTiles}]".toLabel(fontSize = 14)).row()
            if (!preview.zoneFullyVisible)
                add("Part of the zone is not visible: you will only learn how many targets were hit".toLabel(fontSize = 14)).row()
        }

        addSeparator().pad(0f)
        row().pad(5f)

        val fireButton = "Fire a volley".toTextButton().apply { color = Color.RED }
        val reason = if (!worldScreen.isPlayersTurn) "Available only in your turn" else preview.cannotFireReason
        if (reason != null) {
            add(reason.toLabel(Color.ORANGE, 14)).row()
            fireButton.disable()
            fireButton.label.color = Color.GRAY
        } else {
            fireButton.onClick(attacker.getAttackSound()) {
                val result = attackerView.tryFireVolley(targetTileView)
                if (result != null) for (tileView in result.rocketTiles) showShellBurst(tileView, 0)
                worldScreen.mapHolder.removeUnitActionOverlay()
                worldScreen.shouldUpdate = true
                worldScreen.clearUndoCheckpoints()
            }
        }
        add(fireButton)
        row()
    }

    /** A short orange flash over the tiles a shell (or a rocket of a volley) hit */
    private fun showShellBurst(targetTileView: TileView, blastRadius: Int) {
        val targetTileGroup = worldScreen.mapHolder.tileGroups[targetTileView] ?: return
        val burst = ImageGetter.getCircle(Color.ORANGE)
        burst.setSize(10f)
        burst.setOrigin(Align.center)
        burst.addAction(Actions.sequence(
            Actions.fadeOut(0f),
            Actions.parallel(
                Actions.fadeIn(0.3f, Interpolation.pow2In),
                Actions.scaleTo(15f + 25f * blastRadius, 15f + 25f * blastRadius, 0.3f, Interpolation.linear),
            ),
            Actions.fadeOut(0.6f, Interpolation.pow2Out),
            Actions.removeActor()
        ))
        burst.x = targetTileGroup.x + targetTileGroup.width / 2 - 5f
        burst.y = targetTileGroup.y + targetTileGroup.height / 2 - 5f
        worldScreen.mapHolder.addActorToTileGroupMap(burst)
    }

    private fun simulateAirsweep(attacker: MapUnitCombatantView, targetTileView: TileView) {
        val attackerView = attacker.getUnitView().tryGetMapUnitView()!!
        clear()

        add(createCombatantHeader(attacker))

        val canAttack = attackerView.canAttack()

        val defenderLabel = Label("???", skin)
        add(defenderLabel).row()

        addSeparator().pad(0f)

        val attackIcon = Fonts.rangedStrength
        add(attacker.getAttackingStrength().tr() + attackIcon)
        add("???$attackIcon").row()

        val attackerModifiers =
                attackerView.getAirSweepAttackModifiers().map {
                    getModifierTable(it.key, it.value)
                }

        add(createModifiersScroll(attackerModifiers)).pad(0f).uniformX().fillY()
        add().uniformX().row()

        add(getHealthBar(attacker.getMaxHealth(), attacker.getHealth(), attacker.getHealth(), attacker.getHealth()))
        add(getHealthBar(attacker.getMaxHealth(), attacker.getMaxHealth(), attacker.getMaxHealth(), attacker.getMaxHealth()))
        row().pad(5f)

        val attackButton = "Air Sweep".toTextButton().apply { color = Color.RED }

        val canReach = attackerView.getTilesInAttackRange().contains(targetTileView)

        if (!worldScreen.isPlayersTurn || !attackerView.canAttack() || !canReach || !canAttack) {
            attackButton.disable()
            attackButton.label.color = Color.GRAY
        }
        else {
            attackButton.onClick(attacker.getAttackSound()) {
                attackerView.tryAirSweep(targetTileView)
                worldScreen.mapHolder.removeUnitActionOverlay() // the overlay was one of attacking
                worldScreen.shouldUpdate = true
            }
        }

        add(attackButton).colspan(2)
    }
}
