package ru.lumastack.lumawork.ui.assistant

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

internal object AssistantIcons {
    val ArrowUp = outline("ArrowUp", "M12 19V5 M5 12L12 5L19 12")
    val Copy = outline("Copy", "M9 8H19Q21 8 21 10V19Q21 21 19 21H10Q8 21 8 19V10Q8 8 10 8 M5 16H4Q3 16 3 15V5Q3 3 5 3H15Q16 3 16 4V5")
    val History = outline("History", "M3 5V10H8 M3 10A9 9 0 1 1 4.5 18 M12 7V12L16 14")
    val Mic = outline("Mic", "M9 6A3 3 0 0 1 15 6V11A3 3 0 0 1 9 11Z M5 11A7 7 0 0 0 19 11 M12 18V21 M9 21H15")
    val NewChat = outline("NewChat", "M11 4H5Q3 4 3 6V19Q3 21 5 21H18Q20 21 20 19V13 M17 4L20 7 M10 14L11 10L18 3Q19 2 20 3L21 4Q22 5 21 6L14 13Z")
    val Document = outline("Document", "M6 3H14L19 8V21H6Z M14 3V8H19 M9 13H16 M9 17H16")
    val Photo = outline("Photo", "M3 5Q3 3 5 3H19Q21 3 21 5V19Q21 21 19 21H5Q3 21 3 19Z M3 17L8 12L12 16L16 11L21 16 M9 7A1 1 0 1 1 7 7A1 1 0 1 1 9 7Z")
    val Camera = outline("Camera", "M3 8Q3 6 5 6H8L10 3H14L16 6H19Q21 6 21 8V18Q21 20 19 20H5Q3 20 3 18Z M16 13A4 4 0 1 1 8 13A4 4 0 1 1 16 13Z")

    private fun outline(name: String, path: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            PathParser().parsePathString(path).toNodes(),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }.build()
}
