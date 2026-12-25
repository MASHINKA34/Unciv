package com.unciv.ui.screens.worldscreen.unit.presenter

import com.unciv.view.isCivilian
import com.unciv.view.isPreparingAirSweep
import com.unciv.view.isPreparingParadrop
import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.utils.Align
import com.unciv.logic.map.HexCoord
import com.unciv.models.ruleset.unique.UniqueType
import com.unciv.models.translations.tr
import com.unciv.ui.components.extensions.surroundWithCircle
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.widgets.UnitIconGroup
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.screens.pickerscreens.PromotionPickerScreen
import com.unciv.ui.screens.pickerscreens.UnitRenamePopup
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.unit.UnitTable
import com.unciv.view.MapUnitView
import yairm210.purity.annotations.Readonly

class UnitPresenter(private val unitTable: UnitTable, private val worldScreen: WorldScreen) : UnitTable.Presenter {

    val selectedUnit : MapUnitView?
        get() = selectedUnits.firstOrNull()

    /** This is in preparation for multi-select and multi-move  */
    val selectedUnits = ArrayList<MapUnitView>()

    // Whether the (first) selected unit is in unit-swapping mode
    var selectedUnitIsSwapping = false

    // Whether the (first) selected unit is in road-connecting mode
    var selectedUnitIsConnectingRoad = false

    override val position: HexCoord?
        get() = selectedUnit?.getTile()?.position()

    fun selectUnit(unitView: MapUnitView? = null, append: Boolean = false) {
        if (!append) selectedUnits.clear()
        if (unitView != null) {
            selectedUnits.add(unitView)
            if (unitView.isPreparingParadrop() || unitView.isPreparingAirSweep())
                unitView.tryResetAction()
        }
        selectedUnitIsSwapping = false
        selectedUnitIsConnectingRoad = false
    }

    override fun update() {
        val unit = selectedUnit ?: return
        // The unit that was selected, was captured. It exists but is no longer ours.
        val civView = worldScreen.selectedGameView.civView
        val captured = unit.civ() != civView && !civView.isSpectator()
        // The unit that was there no longer exists
        val disappeared = unit.hasDisappeared()
        if (captured || disappeared) {
            unitTable.selectUnit()
            worldScreen.shouldUpdate = true
            return
        }

        // set texts - this is valid even when it's the same unit, because movement points and health change
        // single selected unit
        if (selectedUnits.size == 1) with(unitTable) {
            separator.isVisible = true
            nameLabelText = buildNameLabelText(unit)
            unitNameLabel.clearListeners()
            unitNameLabel.onClick {
                if (!worldScreen.canChangeState) return@onClick
                UnitRenamePopup(
                    screen = worldScreen,
                    unit = unit,
                    actionOnClose = {
                        unitNameLabel.setText(buildNameLabelText(unit))
                        shouldUpdate = true
                    }
                )
            }

            descriptionTable.clear()
            descriptionTable.defaults().pad(2f)
            descriptionTable.add(Fonts.movement + unit.getMovementString()).padRight(10f)

            val baseUnit = unit.getBaseUnit()
            if (!unit.isCivilian())
                descriptionTable.add(Fonts.strength + baseUnit.strength.tr()).padRight(10f)

            if (baseUnit.rangedStrength != 0)
                descriptionTable.add(Fonts.rangedStrength + baseUnit.rangedStrength.tr())
                    .padRight(10f)

            if (baseUnit.isRanged())
                descriptionTable.add(Fonts.range + unit.getRange().tr()).padRight(10f)

            val interceptionRange = unit.getInterceptionRange()
            if (interceptionRange > 0) {
                descriptionTable.add(ImageGetter.getStatIcon("InterceptRange")).size(20f)
                descriptionTable.add(interceptionRange.tr()).padRight(10f)
            }

            if (!unit.isCivilian()) {
                descriptionTable.add("XP".toLabel().apply {
                    onClick {
                        if (selectedUnit == null) return@onClick
                        worldScreen.game.pushScreen { PromotionPickerScreen(unit) }
                    }
                })
                descriptionTable.add(
                    unit.xp.tr() + "/" + unit.xpForNextPromotion().tr()
                )
            }

            // Unciv Online: shells loaded into a railway gun - an icon and count per kind, then loaded/capacity
            if (unit.firesShells()) {
                for (option in unit.getShellFireOptions()) {
                    descriptionTable.add(ImageGetter.getConstructionPortrait(option.shellName, 20f))
                    descriptionTable.add(option.loaded.tr()).padRight(5f)
                }
                descriptionTable.add("${unit.getLoadedShellCount()}/${unit.getShellCapacity()}".toLabel()).padRight(10f)
            }

            // Unciv Online: the volley of a Katyusha - rockets, damage, distance
            if (unit.firesVolley()) {
                val preview = unit.getVolleyPreview(unit.getTile())
                if (preview != null) {
                    descriptionTable.row()
                    descriptionTable.add("Volley: [${preview.rockets}]×[${preview.damage}] HP, [${preview.minDistance}]-[${preview.maxDistance}] tiles"
                        .toLabel(fontSize = 14)).colspan(descriptionTable.columns).left()
                }
            }

            // Unciv Online (pack 2): free pillages of the Diversant left this turn
            val freePillages = unit.getFreePillagesPerTurn()
            if (freePillages > 0)
                descriptionTable.add("Free pillages: [${unit.getFreePillagesLeft()}/$freePillages]".toLabel()).padRight(10f)

            // Unciv Online, stage 6: the mines a sapper holds, stock/capacity
            if (unit.isSapper())
                descriptionTable.add("Mines: [${unit.getMineStock()}/${unit.getMineCapacity()}]".toLabel()).padRight(10f)

            // Unciv Online (pack 5): crew, position, grenade, fallen comrades, healing blocks - each on its own row under the stats
            // + pack 4: stealth of the Plastuns, + stage 9: poison and frost of the Undead
            for (line in unit.getSovietStatusLines() + unit.getStealthStatusLines() + unit.getUndeadStatusLines()) {
                descriptionTable.row()
                descriptionTable.add(line.toLabel(fontSize = 14)).colspan(descriptionTable.columns).left()
            }

            // Unciv Online, stage 9: every unit of a pack of the Undead, the front first - a click brings one to the front (to promote it)
            val packMembers = unit.getPackMembers()
            if (packMembers.isNotEmpty()) {
                descriptionTable.row()
                descriptionTable.add("Pack of [${packMembers.size}]: tap a unit to bring it to the front".toLabel(fontSize = 14))
                    .colspan(descriptionTable.columns).left()
            }
            for ((index, member) in packMembers.withIndex()) {
                descriptionTable.row()
                val text = "{Pack unit [${index + 1}]: [${member.health}] HP, [${member.xp}] XP, promotions: [${member.promotionCount}]}" +
                    if (member.isFront) " - {In front}" else ""
                val label = text.toLabel(fontColor = if (member.isFront) Color.GOLD else Color.WHITE, fontSize = 14)
                if (!member.isFront) label.onClick {
                    if (!worldScreen.canChangeState) return@onClick
                    if (unit.tryBringPackMemberToFront(member.id)) {
                        unitTable.shouldUpdate = true
                        worldScreen.shouldUpdate = true
                    }
                }
                descriptionTable.add(label).colspan(descriptionTable.columns).left()
            }

            if (baseUnit.religiousStrength > 0) {
                descriptionTable.add(ImageGetter.getStatIcon("ReligiousStrength")).size(20f)
                descriptionTable.add((baseUnit.religiousStrength - unit.religiousStrengthLost).tr())
            }

            if (unit.getPromotionNames().size != promotionsTable.children.size) // The unit has been promoted! Reload promotions!
                shouldUpdate = true
        } else with(unitTable) { // multiple selected units
            nameLabelText = ""
            descriptionTable.clear()
        }
    }

    override fun updateWhenNeeded() {
        val unit = selectedUnit ?: return
        // single selected unit
        if (selectedUnits.size == 1) with(unitTable) {

            unitIconHolder.add(UnitIconGroup(unit, 30f)).pad(5f)

            for (promotion in unit.getPromotions())
                if (!promotion.hasUnique(UniqueType.NotShownOnWorldScreen))
                    promotionsTable.add(ImageGetter.getPromotionPortrait(promotion.name, 20f))
                        .padBottom(2f)

            for (status in unit.getStatusMap().values) {
                if (status.uniques.any { it.type == UniqueType.NotShownOnWorldScreen }) continue

                val group = ImageGetter.getPromotionPortrait(status.name)
                val turnsLeft = "${status.turnsLeft}${Fonts.turn}".toLabel(fontSize = 8)
                    .surroundWithCircle(15f, color = ImageGetter.CHARCOAL)
                group.addActor(turnsLeft)
                turnsLeft.setPosition(group.width, 0f, Align.bottomRight)
                promotionsTable.add(group).padBottom(2f)
            }

            // Since Clear also clears the listeners, we need to re-add them every time
            promotionsTable.onClick {
                if (selectedUnit == null || promotionsTable.children.isEmpty) return@onClick
                worldScreen.game.pushScreen { PromotionPickerScreen(unit) }
            }

            unitIconHolder.onClick {
                worldScreen.openCivilopedia(unit.getBaseUnit().makeLink())
            }
        } else { // multiple selected units
            for (selectedUnitView in selectedUnits)
                unitTable.unitIconHolder.add(UnitIconGroup(selectedUnitView, 30f)).pad(5f)
        }
    }

    @Readonly
    private fun buildNameLabelText(unit: MapUnitView) : String {
        var nameLabelText = unit.displayName().tr(true)
        if (unit.unitHealth < 100) nameLabelText += " (${unit.unitHealth.tr()})"
        val packSize = unit.getPackSize() // Unciv Online, stage 9: a pack of the Undead
        if (packSize > 1) nameLabelText += " ×$packSize"
        return nameLabelText
    }

}
