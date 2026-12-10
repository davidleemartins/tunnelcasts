package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.dp
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlin.math.roundToInt

// The mark from the comps, as drawn there: a 802x508 box whose path sits
// under two transforms, kept as groups so the numbers match the source.
private const val LOGO_PATH =
    "M8862.21,4412.39C8858.82,4405.88 8860.69,4397.86 8866.6,4393.52C8872.52,4389.17 8880.73,4389.78" +
    " 8885.93,4394.97C8885.97,4394.97 8885.98,4394.98 8886,4395C9119,4628 9262,4841 9522,5345" +
    "C9596,5489 9676,5635 9700,5670C9794,5810 9971,5956 10134,6030C10177,6049 10203,6067 10209,6082" +
    "C10214,6095 10225,6248 10234,6422L10250,6738L10192,6797C10119,6869 10095,6931 10102,7024" +
    "C10122,7274 10430,7377 10603,7191C10715,7072 10704,6914 10576,6788L10522,6734L10527,6440" +
    "C10531,6239 10536,6141 10544,6133C10550,6126 10597,6116 10649,6110C10700,6104 10759,6096" +
    " 10779,6091C10848,6076 10843,6070 11100,6443C11218,6616 11222,6623 11214,6658C11209,6679" +
    " 11206,6733 11205,6780C11205,6922 11270,7011 11403,7051C11652,7128 11868,6867 11744,6640" +
    "C11699,6557 11629,6509 11519,6487L11458,6475L11299,6211C11211,6066 11140,5943 11140,5936" +
    "C11140,5930 11167,5898 11201,5865C11323,5744 11381,5619 11382,5474C11384,5269 11312,5146" +
    " 11100,4990C10800,4768 10642,4501 10410,3824C10339,3616 10248,3437 10157,3325C9980,3108 9719,2966" +
    " 9427,2928C9334,2916 4367,2933 4225,2946C3792,2985 3614,3331 3924,3532C4049,3613 4522.98,3639" +
    " 4900.98,3640C5061.98,3640 4192.21,4274.27 4192.21,5526.83C4192.21,6888.89 5298.02,7994.7" +
    " 6660.08,7994.7C8022.13,7994.7 9127.95,6888.89 9127.95,5526.83C9127.95,5125.93 9032.15,4747.23" +
    " 8862.21,4412.39ZM5160.49,5249.88C5144.18,5265.14 5119.9,5268.16 5100.34,5257.36C5080.79,5246.57" +
    " 5070.41,5224.42 5074.62,5202.48C5225.14,4464.78 5878.21,3908.96 6660.08,3908.96C7553.01,3908.96" +
    " 8277.95,4633.9 8277.95,5526.83C8277.95,6012.58 8063.42,6448.62 7724.02,6745.28C7707.05,6759.92" +
    " 7682.57,6761.92 7663.44,6750.23C7644.32,6738.54 7634.95,6715.84 7640.25,6694.06C7666.26,6583.56" +
    " 7680,6468.36 7680,6349.97C7680,5522.05 7007.83,4849.88 6179.91,4849.88C5786.45,4849.88 5428.17,5001.69" +
    " 5160.49,5249.88ZM6179.91,7000.07C5821.11,7000.07 5529.82,6708.77 5529.82,6349.97C5529.82,5991.18" +
    " 5821.11,5699.88 6179.91,5699.88C6538.7,5699.88 6830,5991.18 6830,6349.97C6830,6708.77 6538.7,7000.07" +
    " 6179.91,7000.07Z"

private val logo: ImageVector by lazy {
    ImageVector.Builder(
        name = "Slowcast",
        defaultWidth = 802.dp,
        defaultHeight = 508.dp,
        viewportWidth = 802f,
        viewportHeight = 508f,
    ).apply {
        group(translationX = -376.783f, translationY = -224.53f) {
            group(scaleX = 0.1f, scaleY = -0.1f, translationY = 1024f) {
                addPath(
                    pathData = addPathNodes(LOGO_PATH),
                    pathFillType = PathFillType.EvenOdd,
                    fill = SolidColor(Color.Black),
                )
            }
        }
    }.build()
}

/** The Slowcast mark, [widthPx] LP3 px wide, in the theme's content colour. */
@Composable
fun SlowLogo(widthPx: Int, modifier: Modifier = Modifier) {
    Image(
        imageVector = logo,
        contentDescription = null,
        modifier = modifier.width(widthPx.lp3Dp()).height((widthPx * 508f / 802f).roundToInt().lp3Dp()),
        colorFilter = ColorFilter.tint(LightThemeTokens.colors.content),
    )
}
