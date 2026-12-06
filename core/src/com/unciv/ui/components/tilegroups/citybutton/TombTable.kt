package com.unciv.ui.components.tilegroups.citybutton

import com.badlogic.gdx.graphics.Color
import com.badlogic.gdx.utils.Align
import com.unciv.ui.components.extensions.toLabel
import com.unciv.ui.components.widgets.BorderedTable
import com.unciv.ui.images.ImageGetter
import com.unciv.ui.screens.basescreen.BaseScreen

/**
 *  Unciv Online (pack 4): the little badge over a city with a tomb of the Mechanites - the chance that a squad rises from it
 *  next turn, for those who detect it (see [com.unciv.online.MechaniteTombs.getVisibleChance] and [com.unciv.view.ForeignCityView.getTombLabel]).
 */
internal class TombTable(text: String) : BorderedTable(
    path = "WorldScreen/CityButton/TombTable",
    defaultBgShape = BaseScreen.skinStrings.roundedEdgeRectangleSmallShape,
    defaultBgBorder = BaseScreen.skinStrings.roundedEdgeRectangleSmallShape
) {
    init {
        pad(2f, 5f, 2f, 5f)
        borderSize = 2f
        bgColor = ImageGetter.CHARCOAL
        bgBorderColor = TOMB_COLOR
        add(text.toLabel(fontColor = TOMB_COLOR, fontSize = 12, alignment = Align.center)).grow().center()
    }

    companion object {
        val TOMB_COLOR: Color = Color.valueOf("#7CF0A8")
    }
}
