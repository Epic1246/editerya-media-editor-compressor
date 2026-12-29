package com.editerya.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

// Editorial wooden pencil palette matching Editerya's launcher icon & Cream & Cello theme
private val PencilOutline = Color(0xFF3B1B0C)
private val PencilOutlineWarm = Color(0xFF562812)
private val PencilEraser = Color(0xFFC46B53)
private val PencilInfoEraser = Color(0xFFB85C45)
private val PencilFerrule = Color(0xFFE3CEB0)
private val PencilInfoFerrule = Color(0xFFD9C2A3)
private val PencilFerruleGroove = Color(0xFF844B27)
private val PencilBarrelHighlight = Color(0xFFF4BA36)
private val PencilBarrelMid = Color(0xFFDE8A16)
private val PencilBarrelShadow = Color(0xFFA65314)
private val PencilInfoBarrel = Color(0xFF844B27)
private val PencilInfoBarrelHighlight = Color(0xFFC48147)
private val PencilWoodCone = Color(0xFFEED2AC)
private val PencilInfoWoodCone = Color(0xFFEACBA3)
private val PencilGraphite = Color(0xFF24150E)

/**
 * Editorial wooden pencil accent for section headers (`Target Size`, `Trim Video`, `More Tools`).
 * Combines the golden-ochre 3-facet wooden pencil model matching Editerya's app icon with a
 * subtle 14° italic slant aligned to the adjacent Playfair Display Italic section headings.
 */
@Composable
fun EditorialSectionPencilAccent(
    modifier: Modifier = Modifier
) {
    val eraserPath = remember { Path() }
    val conePath = remember { Path() }
    val graphitePath = remember { Path() }

    Canvas(
        modifier = modifier.size(width = 14.dp, height = 22.dp)
    ) {
        val sx = size.width / 20f
        val sy = size.height / 32f
        val unit = (sx + sy) * 0.5f

        val contourStroke = Stroke(
            width = 1.0f * unit,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        rotate(degrees = 14f, pivot = Offset(10f * sx, 16f * sy)) {
            val left = 6.7f * sx
            val right = 13.3f * sx
            val bodyWidth = right - left
            val centerX = 10.0f * sx

            // 1. Rounded terracotta eraser cap (top)
            eraserPath.reset()
            eraserPath.moveTo(left, 5.4f * sy)
            eraserPath.lineTo(left, 3.4f * sy)
            eraserPath.cubicTo(
                left, 1.9f * sy,
                7.9f * sx, 1.3f * sy,
                centerX, 1.3f * sy
            )
            eraserPath.cubicTo(
                12.1f * sx, 1.3f * sy,
                right, 1.9f * sy,
                right, 3.4f * sy
            )
            eraserPath.lineTo(right, 5.4f * sy)
            eraserPath.close()
            drawPath(path = eraserPath, color = PencilEraser)
            drawPath(path = eraserPath, color = PencilOutline, style = contourStroke)

            // 2. Warm champagne brass ferrule collar with delicate center groove
            val ferruleTop = 5.4f * sy
            val ferruleHeight = 3.0f * sy
            drawRect(
                color = PencilFerrule,
                topLeft = Offset(left, ferruleTop),
                size = Size(bodyWidth, ferruleHeight)
            )
            drawLine(
                color = PencilFerruleGroove,
                start = Offset(left + 0.35f * sx, 6.9f * sy),
                end = Offset(right - 0.35f * sx, 6.9f * sy),
                strokeWidth = 0.75f * unit
            )
            drawRect(
                color = PencilOutline,
                topLeft = Offset(left, ferruleTop),
                size = Size(bodyWidth, ferruleHeight),
                style = contourStroke
            )

            // 3. Golden-ochre 3-facet wooden barrel (echoing launcher icon)
            val barrelTop = 8.4f * sy
            val barrelBottom = 23.6f * sy
            val barrelHeight = barrelBottom - barrelTop
            val facet1W = 2.15f * sx
            val facet2W = 2.30f * sx
            val facet3W = bodyWidth - facet1W - facet2W

            drawRect(
                color = PencilBarrelHighlight,
                topLeft = Offset(left, barrelTop),
                size = Size(facet1W, barrelHeight)
            )
            drawRect(
                color = PencilBarrelMid,
                topLeft = Offset(left + facet1W, barrelTop),
                size = Size(facet2W, barrelHeight)
            )
            drawRect(
                color = PencilBarrelShadow,
                topLeft = Offset(left + facet1W + facet2W, barrelTop),
                size = Size(facet3W, barrelHeight)
            )
            drawRect(
                color = PencilOutline,
                topLeft = Offset(left, barrelTop),
                size = Size(bodyWidth, barrelHeight),
                style = contourStroke
            )

            // 4. Sharpened birch wood cone
            val tipY = 30.8f * sy
            conePath.reset()
            conePath.moveTo(left, barrelBottom)
            conePath.lineTo(right, barrelBottom)
            conePath.lineTo(centerX, tipY)
            conePath.close()
            drawPath(path = conePath, color = PencilWoodCone)
            drawPath(path = conePath, color = PencilOutline, style = contourStroke)

            // 5. Crisp espresso-black graphite point
            val graphiteY = 28.05f * sy
            graphitePath.reset()
            graphitePath.moveTo(8.75f * sx, graphiteY)
            graphitePath.lineTo(11.25f * sx, graphiteY)
            graphitePath.lineTo(centerX, tipY)
            graphitePath.close()
            drawPath(path = graphitePath, color = PencilGraphite)
        }
    }
}

/**
 * Custom editorial Info (`ⓘ`) icon rendered to the left of the `Editerya` title.
 * Forms an unmistakable lowercase `i` inside the circular ring using a miniature sharpened
 * wooden pencil: the rounded eraser cap acts as the dot of `i`, separated by a clean gap from
 * the faceted wooden shaft and sharpened graphite nib forming the stem.
 */
@Composable
fun EditorialPencilInfoIcon(
    contentDescription: String,
    modifier: Modifier = Modifier,
    ringColor: Color = MaterialTheme.colorScheme.secondary
) {
    val conePath = remember { Path() }
    val graphitePath = remember { Path() }

    Canvas(
        modifier = modifier
            .size(20.dp)
            .semantics {
                this.contentDescription = contentDescription
                this.role = Role.Image
            }
    ) {
        val s = minOf(size.width, size.height) / 24f

        // 1. Outer info ring
        drawCircle(
            color = ringColor,
            radius = 9.6f * s,
            center = Offset(12f * s, 12f * s),
            style = Stroke(width = 1.65f * s)
        )

        // 2. Rounded eraser cap forming the dot of 'i'
        drawRoundRect(
            color = PencilInfoEraser,
            topLeft = Offset(10.45f * s, 5.1f * s),
            size = Size(3.1f * s, 2.45f * s),
            cornerRadius = CornerRadius(1.22f * s, 1.22f * s)
        )
        drawRoundRect(
            color = PencilOutlineWarm,
            topLeft = Offset(10.45f * s, 5.1f * s),
            size = Size(3.1f * s, 2.45f * s),
            cornerRadius = CornerRadius(1.22f * s, 1.22f * s),
            style = Stroke(width = 0.65f * s)
        )

        // 3. Brass ferrule collar below the crisp 'i' dot gap
        drawRoundRect(
            color = PencilInfoFerrule,
            topLeft = Offset(10.45f * s, 9.1f * s),
            size = Size(3.1f * s, 1.25f * s),
            cornerRadius = CornerRadius(0.35f * s, 0.35f * s)
        )
        drawRoundRect(
            color = ringColor,
            topLeft = Offset(10.45f * s, 9.1f * s),
            size = Size(3.1f * s, 1.25f * s),
            cornerRadius = CornerRadius(0.35f * s, 0.35f * s),
            style = Stroke(width = 0.55f * s)
        )

        // 4. Faceted wooden barrel forming the stem of 'i'
        drawRect(
            color = PencilInfoBarrel,
            topLeft = Offset(10.45f * s, 10.35f * s),
            size = Size(3.1f * s, 4.85f * s)
        )
        drawRect(
            color = PencilInfoBarrelHighlight.copy(alpha = 0.65f),
            topLeft = Offset(11.2f * s, 10.35f * s),
            size = Size(0.95f * s, 4.85f * s)
        )

        // 5. Sharpened wood cone
        conePath.reset()
        conePath.moveTo(10.45f * s, 15.2f * s)
        conePath.lineTo(13.55f * s, 15.2f * s)
        conePath.lineTo(12.0f * s, 18.75f * s)
        conePath.close()
        drawPath(path = conePath, color = PencilInfoWoodCone)
        drawPath(
            path = conePath,
            color = PencilOutlineWarm,
            style = Stroke(width = 0.6f * s, join = StrokeJoin.Round)
        )

        // 6. Crisp graphite point
        graphitePath.reset()
        graphitePath.moveTo(11.35f * s, 17.25f * s)
        graphitePath.lineTo(12.65f * s, 17.25f * s)
        graphitePath.lineTo(12.0f * s, 18.75f * s)
        graphitePath.close()
        drawPath(path = graphitePath, color = PencilGraphite)
    }
}
