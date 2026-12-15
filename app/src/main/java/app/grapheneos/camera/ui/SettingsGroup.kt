package app.grapheneos.camera.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import androidx.core.view.children
import androidx.core.view.isGone
import com.google.android.material.listitem.ListItemLayout

/**
 * A Material 3 Expressive segmented list. Its rows share one outline, with large corners at both
 * ends and small ones in between, and the rows the current mode hides do not count: the outline
 * always closes around what is on screen.
 */
class SettingsGroup @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {

    private var shownRows = emptyList<ListItemLayout>()

    init {
        orientation = VERTICAL
    }

    // A row that appears or goes always brings a measure pass with it
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val rows = children.filterIsInstance<ListItemLayout>().filterNot { it.isGone }.toList()
        if (rows != shownRows) {
            shownRows = rows
            rows.forEachIndexed { index, row -> row.updateAppearance(index, rows.size) }
        }

        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
