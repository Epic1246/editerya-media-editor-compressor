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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// Realistic Variation 1 ("Altın Sedir · Oyma Yaka & Parlak Grafit · İkon Master") palette
private val PencilOutline = Color(0xFF3B1B0C)
private val PencilOutlineWarm = Color(0xFF562812)
private val PencilCollarLine = Color(0xFF5C2B10)

private val PencilEraserLight = Color(0xFFDF8B74)
private val PencilEraserMid = Color(0xFFC46850)
private val PencilEraserShadow = Color(0xFF8E3F2E)
private val PencilEraserSheen = Color(0xFFFFF5EC)

private val PencilFerruleLeft = Color(0xFFF5E8D2)
private val PencilFerruleGleam = Color(0xFFFFF8EC)
private val PencilFerruleMid = Color(0xFFC9A677)
private val PencilFerruleShadow = Color(0xFF8B663C)
private val PencilFerruleGroove = Color(0xFF6E4B26)

private val PencilFacet1Start = Color(0xFFFDE178)
private val PencilFacet1End = Color(0xFFF4B42B)
private val PencilFacet2Start = Color(0xFFE69016)
private val PencilFacet2End = Color(0xFFC66C0E)
private val PencilFacet3Start = Color(0xFFA44E10)
private val PencilFacet3End = Color(0xFF763109)
private val PencilLacquerSheen = Color(0xFFFFF8DC)
private val PencilRidgeLight = Color(0xFFFFF2C4)
private val PencilRidgeShadow = Color(0xFF4E2109)

private val PencilWoodLight = Color(0xFFF8E4C7)
private val PencilWoodMid = Color(0xFFE4BA89)
private val PencilWoodShadow = Color(0xFFB98451)
private val PencilWoodGrainLeft = Color(0xFF9E6A3B)
private val PencilWoodGrainMid = Color(0xFFA97443)
private val PencilWoodGrainRight = Color(0xFF7D4F27)
private val PencilWoodRimLight = Color(0xFFFFF7EA)

private val PencilGraphiteLight = Color(0xFF473B35)
private val PencilGraphiteMid = Color(0xFF241712)
private val PencilGraphiteDeep = Color(0xFF140B08)
private val PencilGraphiteSheen = Color(0xFFFFFDF9)

// Pencil-shaped Info (ⓘ) icon palette
private val PencilInfoEraser = Color(0xFFB85C45)
private val PencilInfoFerrule = Color(0xFFD9C2A3)
private val PencilInfoBarrel = Color(0xFF844B27)
private val PencilInfoBarrelHighlight = Color(0xFFC48147)
private val PencilInfoWoodCone = Color(0xFFEACBA3)
private val PencilGraphite = Color(0xFF24150E)

/**
 * Realistic editorial wooden pencil accent ("Altın Sedir · Oyma Yaka & Parlak Grafit · İkon Master")
 * for section headers (`Target Size`, `Trim Video`, `More Tools`).
 * Matches Editerya's launcher icon with multi-stop 3-facet golden-cedar lacquer gradients, a
 * 3-arch scalloped wood collar, cedar wood-grain fibers, a crimped brushed-brass ferrule,
 * a glossy graphite point with specular glint, and a soft paper shadow at a `38°` editorial slant.
 */
@Composable
fun EditorialSectionPencilAccent(
    modifier: Modifier = Modifier
) {
    val shadowPath = remember { Path() }
    val conePath = remember { Path() }
    val coneOutlinePath = remember { Path() }
    val graphitePath = remember { Path() }
    val barrelPath = remember { Path() }
    val scallopPath = remember { Path() }
    val eraserPath = remember { Path() }
    val eraserSheenPath = remember { Path() }

    Canvas(
        modifier = modifier.size(width = 24.dp, height = 30.5.dp)
    ) {
        val sx = size.width / 26f
        val sy = size.height / 33f
        val unit = (sx + sy) * 0.5f

        val left = 6.5f * sx
        val right = 13.5f * sx
        val bw = right - left
        val centerX = 10.0f * sx
        val f1 = bw * 0.31f
        val f2 = bw * 0.38f
        val f3 = bw - f1 - f2
        val x1 = left + f1
        val x2 = x1 + f2

        val yEraseTop = 1.4f * sy
        val yFerTop = 5.3f * sy
        val yBarTop = 8.7f * sy
        val yBarBot = 23.0f * sy
        val yGraph = 28.0f * sy
        val yTip = 31.1f * sy
        val tipRatio = (31.1f - 28.0f) / (31.1f - 23.0f)
        val gLeft = centerX - (centerX - left) * tipRatio
        val gRight = centerX + (right - centerX) * tipRatio

        val contourStroke = Stroke(
            width = 0.62f * unit,
            cap = StrokeCap.Round,
            join = StrokeJoin.Round
        )

        // 0. Soft offset cast shadow on Cream paper
        withTransform({
            translate(left = 2.65f * sx, top = 1.85f * sy)
            rotate(degrees = 38f, pivot = Offset(10f * sx, 16f * sy))
        }) {
            shadowPath.reset()
            shadowPath.moveTo(left + 0.2f * sx, yEraseTop + 1.7f * sy)
            shadowPath.cubicTo(
                left + 0.2f * sx, yEraseTop + 0.3f * sy,
                right - 0.2f * sx, yEraseTop + 0.3f * sy,
                right - 0.2f * sx, yEraseTop + 1.7f * sy
            )
            shadowPath.lineTo(right, yBarBot)
            shadowPath.lineTo(centerX, yTip + 0.2f * sy)
            shadowPath.lineTo(left, yBarBot)
            shadowPath.close()
            drawPath(path = shadowPath, color = PencilOutline.copy(alpha = 0.14f))
        }

        withTransform({
            translate(left = 2.2f * sx, top = 1.2f * sy)
            rotate(degrees = 38f, pivot = Offset(10f * sx, 16f * sy))
        }) {
            // 1. Shaved cedar wood cone (drawn behind the scalloped lacquer collar)
            conePath.reset()
            conePath.moveTo(left, yBarBot - 0.6f * sy)
            conePath.lineTo(right, yBarBot - 0.6f * sy)
            conePath.lineTo(centerX, yTip)
            conePath.close()
            drawPath(
                path = conePath,
                brush = Brush.linearGradient(
                    0.0f to PencilWoodLight,
                    0.46f to PencilWoodMid,
                    1.0f to PencilWoodShadow,
                    start = Offset(left, yBarBot - 0.6f * sy),
                    end = Offset(right, yBarBot + 1.1f * sy)
                )
            )
            // Delicate wood-grain fibers along cone
            drawLine(
                color = PencilWoodGrainLeft.copy(alpha = 0.45f),
                start = Offset(left + bw * 0.25f, yBarBot + 0.5f * sy),
                end = Offset(centerX - 0.45f * sx, yGraph),
                strokeWidth = 0.35f * unit
            )
            drawLine(
                color = PencilWoodGrainMid.copy(alpha = 0.40f),
                start = Offset(left + bw * 0.52f, yBarBot + 0.7f * sy),
                end = Offset(centerX + 0.05f * sx, yGraph),
                strokeWidth = 0.32f * unit
            )
            drawLine(
                color = PencilWoodGrainRight.copy(alpha = 0.48f),
                start = Offset(left + bw * 0.78f, yBarBot + 0.4f * sy),
                end = Offset(centerX + 0.50f * sx, yGraph),
                strokeWidth = 0.38f * unit
            )
            // Subtle bright left rim on wood cone
            drawLine(
                color = PencilWoodRimLight.copy(alpha = 0.55f),
                start = Offset(left + 0.45f * sx, yBarBot + 0.3f * sy),
                end = Offset(gLeft + 0.15f * sx, yGraph - 0.1f * sy),
                strokeWidth = 0.45f * unit
            )

            // 2. Glossy graphite core + crisp specular glint
            graphitePath.reset()
            graphitePath.moveTo(gLeft, yGraph)
            graphitePath.lineTo(gRight, yGraph)
            graphitePath.lineTo(centerX, yTip)
            graphitePath.close()
            drawPath(
                path = graphitePath,
                brush = Brush.horizontalGradient(
                    0.0f to PencilGraphiteLight,
                    0.55f to PencilGraphiteMid,
                    1.0f to PencilGraphiteDeep,
                    startX = gLeft,
                    endX = gRight
                )
            )
            drawLine(
                color = PencilGraphiteSheen.copy(alpha = 0.62f),
                start = Offset(gLeft + 0.32f * sx, yGraph + 0.2f * sy),
                end = Offset(9.82f * sx, yTip - 0.55f * sy),
                strokeWidth = 0.42f * unit,
                cap = StrokeCap.Round
            )
            coneOutlinePath.reset()
            coneOutlinePath.moveTo(left, yBarBot - 0.2f * sy)
            coneOutlinePath.lineTo(centerX, yTip)
            coneOutlinePath.lineTo(right, yBarBot - 0.2f * sy)
            drawPath(path = coneOutlinePath, color = PencilOutline, style = contourStroke)

            // 3. 3-facet hexagonal lacquered barrel with authentic 3-arch scalloped collar
            barrelPath.reset()
            barrelPath.moveTo(left, yBarTop)
            barrelPath.lineTo(right, yBarTop)
            barrelPath.lineTo(right, yBarBot)
            barrelPath.quadraticTo(
                (x2 + right) * 0.5f, yBarBot + 1.05f * sy,
                x2, yBarBot - 0.15f * sy
            )
            barrelPath.quadraticTo(
                (x1 + x2) * 0.5f, yBarBot + 1.15f * sy,
                x1, yBarBot - 0.15f * sy
            )
            barrelPath.quadraticTo(
                (left + x1) * 0.5f, yBarBot + 1.05f * sy,
                left, yBarBot
            )
            barrelPath.close()

            val clippedBarHeight = (yBarBot - yBarTop) + 1.5f * sy
            clipPath(barrelPath) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(PencilFacet1Start, PencilFacet1End),
                        startX = left,
                        endX = x1
                    ),
                    topLeft = Offset(left, yBarTop),
                    size = Size(f1 + 0.15f * sx, clippedBarHeight)
                )
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(PencilFacet2Start, PencilFacet2End),
                        startX = x1,
                        endX = x2
                    ),
                    topLeft = Offset(x1, yBarTop),
                    size = Size(f2 + 0.15f * sx, clippedBarHeight)
                )
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(PencilFacet3Start, PencilFacet3End),
                        startX = x2,
                        endX = right
                    ),
                    topLeft = Offset(x2, yBarTop),
                    size = Size(f3 + 0.15f * sx, clippedBarHeight)
                )
                // Crisp lacquer bevel & hexagonal ridge highlights
                drawLine(
                    color = PencilLacquerSheen.copy(alpha = 0.58f),
                    start = Offset(left + 0.55f * sx, yBarTop + 0.4f * sy),
                    end = Offset(left + 0.55f * sx, yBarBot + 0.3f * sy),
                    strokeWidth = 0.48f * unit
                )
                drawLine(
                    color = PencilRidgeLight.copy(alpha = 0.48f),
                    start = Offset(x1, yBarTop + 0.2f * sy),
                    end = Offset(x1, yBarBot - 0.1f * sy),
                    strokeWidth = 0.38f * unit
                )
                drawLine(
                    color = PencilRidgeShadow.copy(alpha = 0.38f),
                    start = Offset(x2, yBarTop + 0.2f * sy),
                    end = Offset(x2, yBarBot - 0.1f * sy),
                    strokeWidth = 0.38f * unit
                )
                // Soft contact shadow directly under ferrule
                drawRect(
                    color = PencilOutline.copy(alpha = 0.16f),
                    topLeft = Offset(left + 0.1f * sx, yBarTop),
                    size = Size(bw - 0.2f * sx, 1.15f * sy)
                )
            }

            scallopPath.reset()
            scallopPath.moveTo(left, yBarBot)
            scallopPath.quadraticTo(
                (left + x1) * 0.5f, yBarBot + 1.05f * sy,
                x1, yBarBot - 0.15f * sy
            )
            scallopPath.quadraticTo(
                (x1 + x2) * 0.5f, yBarBot + 1.15f * sy,
                x2, yBarBot - 0.15f * sy
            )
            scallopPath.quadraticTo(
                (x2 + right) * 0.5f, yBarBot + 1.05f * sy,
                right, yBarBot
            )
            drawPath(
                path = scallopPath,
                color = PencilCollarLine,
                style = Stroke(width = 0.58f * unit, cap = StrokeCap.Round)
            )
            drawPath(path = barrelPath, color = PencilOutline, style = contourStroke)

            // 4. Crimped brushed-brass ferrule
            val ferHeight = yBarTop - yFerTop
            val ferRadius = CornerRadius(0.25f * unit, 0.25f * unit)
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    0.0f to PencilFerruleLeft,
                    0.30f to PencilFerruleGleam,
                    0.68f to PencilFerruleMid,
                    1.0f to PencilFerruleShadow,
                    startX = left,
                    endX = right
                ),
                topLeft = Offset(left, yFerTop),
                size = Size(bw, ferHeight),
                cornerRadius = ferRadius
            )
            // Embossed horizontal crimps with subtle bright under-rims
            for (frac in floatArrayOf(0.30f, 0.70f)) {
                val grooveY = yFerTop + ferHeight * frac
                val rimY = yFerTop + ferHeight * (frac + 0.05f)
                drawLine(
                    color = PencilFerruleGroove.copy(alpha = 0.72f),
                    start = Offset(left + 0.2f * sx, grooveY),
                    end = Offset(right - 0.2f * sx, grooveY),
                    strokeWidth = 0.48f * unit
                )
                drawLine(
                    color = PencilGraphiteSheen.copy(alpha = 0.55f),
                    start = Offset(left + 0.2f * sx, rimY),
                    end = Offset(right - 0.2f * sx, rimY),
                    strokeWidth = 0.32f * unit
                )
            }
            // Vertical metallic specular gleam
            drawRect(
                color = Color.White.copy(alpha = 0.42f),
                topLeft = Offset(left + bw * 0.20f, yFerTop + 0.2f * sy),
                size = Size(bw * 0.16f, ferHeight - 0.4f * sy)
            )
            drawRoundRect(
                color = PencilOutline,
                topLeft = Offset(left, yFerTop),
                size = Size(bw, ferHeight),
                cornerRadius = ferRadius,
                style = contourStroke
            )

            // 5. Softly shaded terracotta rubber eraser
            eraserPath.reset()
            eraserPath.moveTo(left + 0.1f * sx, yFerTop)
            eraserPath.lineTo(left + 0.1f * sx, yEraseTop + 1.8f * sy)
            eraserPath.cubicTo(
                left + 0.1f * sx, yEraseTop + 0.35f * sy,
                left + 1.3f * sx, yEraseTop,
                centerX, yEraseTop
            )
            eraserPath.cubicTo(
                right - 1.3f * sx, yEraseTop,
                right - 0.1f * sx, yEraseTop + 0.35f * sy,
                right - 0.1f * sx, yEraseTop + 1.8f * sy
            )
            eraserPath.lineTo(right - 0.1f * sx, yFerTop)
            eraserPath.close()
            drawPath(
                path = eraserPath,
                brush = Brush.horizontalGradient(
                    0.0f to PencilEraserLight,
                    0.42f to PencilEraserMid,
                    1.0f to PencilEraserShadow,
                    startX = left,
                    endX = right
                )
            )
            // Soft curved highlight on upper-left of eraser
            eraserSheenPath.reset()
            eraserSheenPath.moveTo(left + 1.15f * sx, yFerTop - 0.5f * sy)
            eraserSheenPath.lineTo(left + 1.15f * sx, yEraseTop + 1.55f * sy)
            eraserSheenPath.quadraticTo(
                left + 1.45f * sx, yEraseTop + 0.75f * sy,
                left + 2.35f * sx, yEraseTop + 0.55f * sy
            )
            drawPath(
                path = eraserSheenPath,
                color = PencilEraserSheen.copy(alpha = 0.48f),
                style = Stroke(width = 0.55f * unit, cap = StrokeCap.Round)
            )
            drawPath(path = eraserPath, color = PencilOutline, style = contourStroke)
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

/**
 * Aesthetic single-tint diagonal pencil silhouette ("V1 · Klasik Diyagonal Kesik")
 * used inside option chips, recommended badges, and selected keyframe / trim boxes
 * in place of star (`★`) markers. Stays razor-sharp across compact and chip sizes.
 */
@Composable
fun EditorialPencilSilhouetteBadge(
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    tint: Color = MaterialTheme.colorScheme.primary,
    contentDescription: String? = null
) {
    val eraserPath = remember { Path() }
    val tipPath = remember { Path() }

    val semanticsModifier = if (contentDescription != null) {
        modifier
            .size(size)
            .semantics {
                this.contentDescription = contentDescription
                this.role = Role.Image
            }
    } else {
        modifier.size(size)
    }

    Canvas(modifier = semanticsModifier) {
        val s = minOf(this.size.width, this.size.height) / 24f

        withTransform({
            translate(left = -0.35f * s, top = 0.45f * s)
            scale(scaleX = 1.24f, scaleY = 1.24f, pivot = Offset(12f * s, 12f * s))
            rotate(degrees = 42f, pivot = Offset(12f * s, 12f * s))
        }) {
            // 1. Rounded eraser cap
            eraserPath.reset()
            eraserPath.moveTo(9.1f * s, 3.4f * s)
            eraserPath.cubicTo(
                9.1f * s, 2.05f * s,
                10.2f * s, 1.2f * s,
                12.0f * s, 1.2f * s
            )
            eraserPath.cubicTo(
                13.8f * s, 1.2f * s,
                14.9f * s, 2.05f * s,
                14.9f * s, 3.4f * s
            )
            eraserPath.lineTo(14.9f * s, 5.1f * s)
            eraserPath.lineTo(9.1f * s, 5.1f * s)
            eraserPath.close()
            drawPath(path = eraserPath, color = tint)

            // 2. Solid barrel below crisp ferrule negative-space gap
            drawRoundRect(
                color = tint,
                topLeft = Offset(9.1f * s, 6.8f * s),
                size = Size(5.8f * s, 10.4f * s),
                cornerRadius = CornerRadius(0.5f * s, 0.5f * s)
            )

            // 3. Sharp tapered tip below micro collar cut
            tipPath.reset()
            tipPath.moveTo(9.25f * s, 18.6f * s)
            tipPath.lineTo(14.75f * s, 18.6f * s)
            tipPath.lineTo(12.0f * s, 23.1f * s)
            tipPath.close()
            drawPath(path = tipPath, color = tint)
        }
    }
}

