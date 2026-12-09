package com.fastvpn.app.ui

import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp

// Text that is never cut with "…": it wraps to maxLines and, where that is
// not enough, its font steps down (to minSize) until it fits. Rows and
// buttons around it grow with it. Persian and English alike; the layout
// direction is the screen's.
@Composable
fun FitText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = 2,
    minSize: TextUnit = 10.sp,
    textAlign: TextAlign? = null,
) {
    val max = if (style.fontSize.isSpecified) style.fontSize else 16.sp
    Text(
        text, modifier = modifier, style = style, color = color, textAlign = textAlign,
        maxLines = maxLines, softWrap = true, overflow = TextOverflow.Clip,
        autoSize = TextAutoSize.StepBased(minFontSize = minOf(minSize.value, max.value).sp, maxFontSize = max, stepSize = 0.5.sp),
    )
}
