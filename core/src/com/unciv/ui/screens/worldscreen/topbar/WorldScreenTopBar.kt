package com.unciv.ui.screens.worldscreen.topbar

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.graphics.g2d.Batch
import com.badlogic.gdx.scenes.scene2d.Actor
import com.badlogic.gdx.scenes.scene2d.Group
import com.badlogic.gdx.scenes.scene2d.Touchable
import com.badlogic.gdx.scenes.scene2d.ui.Cell
import com.badlogic.gdx.scenes.scene2d.ui.Container
import com.badlogic.gdx.scenes.scene2d.ui.Table
import com.unciv.Constants
import com.unciv.logic.civilization.Civilization
import com.unciv.models.translations.tr
import com.unciv.ui.components.extensions.center
import com.unciv.ui.components.extensions.darken
import com.unciv.ui.components.extensions.setFontSize
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.extensions.toTextButton
import com.unciv.ui.components.fonts.Fonts
import com.unciv.ui.components.input.ClickableCircle
import com.unciv.ui.components.input.KeyboardBinding
import com.unciv.ui.components.input.onActivation
import com.unciv.ui.components.input.onClick
import com.unciv.ui.components.input.onRightClick
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.screens.basescreen.BaseScreen
import com.unciv.ui.screens.overviewscreen.EmpireOverviewCategories
import com.unciv.online.OnlineLogTags
import com.unciv.utils.Log
import com.unciv.ui.screens.worldscreen.WorldScreen
import com.unciv.ui.screens.worldscreen.mainmenu.WorldScreenMenuPopup
import kotlin.math.max


/** Pins the controls to the top corners. Only the data rows reflow when space runs out. */
class WorldScreenTopBar(internal val worldScreen: WorldScreen) : Table() {

    private val statsTable = WorldScreenTopBarStats(this)
    private val resourceTable = WorldScreenTopBarResources(this)
    private val selectedCivTable = SelectedCivilizationTable(worldScreen)
    private val overviewButton = OverviewAndSupplyTable(worldScreen)
    init {
        background = BaseScreen.skinStrings.getUiBackground("WorldScreen/TopBar/StatsTable",
            tintColor = BaseScreen.skinStrings.skinConfig.baseColor.darken(0.5f))
        addActor(statsTable)
        addActor(resourceTable)
        addActor(selectedCivTable)
        addActor(overviewButton)
    }

    internal fun update(civInfo: Civilization) {
        statsTable.update(civInfo)
        resourceTable.update(civInfo)
        selectedCivTable.update(worldScreen)
        overviewButton.update(worldScreen)
        updateLayout()
    }

    internal fun getYForTutorialTask(): Float = y

    private fun updateLayout() {
        val space = TopBarLayout(stage.width, selectedCivTable.width, overviewButton.width,
            statsTable.prefWidth, resourceTable.prefWidth)
        val sideHeight = max(selectedCivTable.height, overviewButton.height) * space.sideScale
        statsTable.setScale(space.statsScale)
        resourceTable.setScale(space.resourcesScale)
        val statsHeight = statsTable.prefHeight
        val resourceHeight = resourceTable.prefHeight
        val headerHeight = max(sideHeight, when {
            space.statsBelow -> 0f
            space.resourcesBelow -> statsHeight
            else -> statsHeight + resourceHeight
        })
        val total = headerHeight + (if (space.statsBelow) statsHeight else 0f) +
            (if (space.resourcesBelow) resourceHeight else 0f)
        setBounds(0f, stage.height - total, stage.width, total)

        fun pin(button: Table, left: Float) {
            button.isTransform = space.sideScale < 1f
            button.setScale(space.sideScale)
            button.setPosition(left, total - (headerHeight + button.height * space.sideScale) / 2f)
        }
        pin(selectedCivTable, 0f)
        pin(overviewButton, width - overviewButton.width * space.sideScale)

        val statsY = when {
            space.statsBelow -> resourceHeight
            space.resourcesBelow -> resourceHeight + (headerHeight - statsHeight) / 2f
            else -> (total + resourceHeight - statsHeight) / 2f
        }
        statsTable.setBounds(space.statsCenter - statsTable.prefWidth / 2f, statsY, statsTable.prefWidth, statsHeight)
        resourceTable.setBounds(space.resourcesCenter - resourceTable.prefWidth / 2f,
            if (space.resourcesBelow) 0f else statsY - resourceHeight, resourceTable.prefWidth, resourceHeight)
        Log.debug(OnlineLogTags.resources, "Turn %d, %s: top bar %.0fx%.0f, center %.0f, scales %.2f/%.2f, below %b/%b",
            worldScreen.gameInfo.turns, worldScreen.selectedCiv.civID, width, height, space.centerWidth,
            space.statsScale, space.resourcesScale, space.statsBelow, space.resourcesBelow)
    }

    private class OverviewAndSupplyTable(worldScreen: WorldScreen) : Table(BaseScreen.skin) {
        val unitSupplyImage = ImageGetter.getImage("OtherIcons/ExclamationMark")
            .apply { color = Color.FIREBRICK }
        val unitSupplyCell: Cell<Actor?>

        init {
            unitSupplyImage.onClick {
                worldScreen.openEmpireOverview(EmpireOverviewCategories.Units)
            }

            val overviewButton = "Overview".toTextButton()
            overviewButton.onActivation(binding = KeyboardBinding.EmpireOverview) {
                worldScreen.openEmpireOverview()
            }

            unitSupplyCell = add()
            add(overviewButton).pad(10f)
            pack()
        }

        fun update(worldScreen: WorldScreen) {
            val newVisible = worldScreen.selectedCiv.stats.getUnitSupplyDeficit() > 0
            if (newVisible == unitSupplyCell.hasActor()) return
            if (newVisible) unitSupplyCell.setActor(unitSupplyImage)
                .size(50f).padLeft(10f)
            else unitSupplyCell.setActor(null).size(0f).pad(0f)
            invalidate()
            pack()
        }
    }

    private class SelectedCivilizationTable(worldScreen: WorldScreen) : Table(BaseScreen.skin) {
        private var selectedCiv = ""
        // Instead of allowing tr() to insert the nation icon - we don't want it scaled with fontSizeMultiplier
        private var selectedCivIcon = Group()
        private val selectedCivIconCell: Cell<Group>
        private val selectedCivLabel = "".toLabel()

        private val menuButton = ImageGetter.getImage("OtherIcons/MenuIcon")
        private val menuButtonWrapper = Container(menuButton)
        private val menuButtonHitArea = ClickableCircle(Constants.headingFontSize * 2.25f)

        init {
            left()
            pad(10f)

            menuButton.touchable = Touchable.disabled
            menuButtonWrapper.size(Constants.headingFontSize * 1.5f)
            menuButtonWrapper.center()
            menuButtonHitArea.onActivation(binding = KeyboardBinding.Menu) { WorldScreenMenuPopup(worldScreen) }
            menuButtonHitArea.onRightClick { WorldScreenMenuPopup(worldScreen, true) }

            val onNationClick = {
                worldScreen.openCivilopedia(worldScreen.selectedCiv.nation.makeLink())
            }
            selectedCivLabel.setFontSize(Constants.headingFontSize)
            selectedCivLabel.onClick(onNationClick)
            selectedCivIcon.onClick(onNationClick)

            add(menuButtonWrapper)
            addActor(menuButtonHitArea) // Will be positioned over menuButtonWrapper in [update]
            selectedCivIconCell = add(selectedCivIcon).padLeft(Constants.defaultFontSize / 1.5f)
            add(selectedCivLabel).padTop(10f - Fonts.getDescenderHeight(Constants.headingFontSize))
                .padLeft(Constants.defaultFontSize / 2.0f)
            pack()
        }

        fun update(worldScreen: WorldScreen) {
            val newCiv = worldScreen.selectedCiv.civID
            if (this.selectedCiv == newCiv) return
            this.selectedCiv = newCiv

            selectedCivIcon = ImageGetter.getNationPortrait(worldScreen.selectedCiv.nation, 25f)
            selectedCivIconCell.setActor(selectedCivIcon)
            selectedCivLabel.setText(newCiv.tr(hideIcons = true))
            invalidate()
            pack()
            menuButtonHitArea.center(menuButtonWrapper)
            menuButtonHitArea.moveBy(menuButtonWrapper.x, menuButtonWrapper.y)
        }
    }

    override fun act(delta: Float) = super.act(delta)
    override fun draw(batch: Batch?, parentAlpha: Float) = super.draw(batch, parentAlpha)
    override fun hit(x: Float, y: Float, touchable: Boolean): Actor? = super.hit(x, y, touchable)
}


/** Measure unscaled content each update. Below 70% use the full width under the buttons. */
class TopBarLayout(width: Float, left: Float, right: Float, stats: Float, resources: Float) {
    val sideScale = minOf(1f, width / (left + right).coerceAtLeast(1f))
    val centerWidth = (width - (left + right) * sideScale).coerceAtLeast(0f)
    val statsBelow = stats * 0.7f > centerWidth
    val resourcesBelow = statsBelow || resources * 0.7f > centerWidth
    private val center = left * sideScale + centerWidth / 2f
    val statsCenter = if (statsBelow) width / 2f else center
    val resourcesCenter = if (resourcesBelow) width / 2f else center
    val statsScale = minOf(1f, (if (statsBelow) width else centerWidth) / stats.coerceAtLeast(1f))
    val resourcesScale = minOf(1f, (if (resourcesBelow) width else centerWidth) / resources.coerceAtLeast(1f))
}
