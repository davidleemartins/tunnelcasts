package com.jomurgel.pocketcasts.ui.components

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.jomurgel.pocketcasts.ui.theme.lp3Dp
import com.thelightphone.sdk.ui.LightLazyScrollView
import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.gridUnitsAsDp

/**
 * A lazy list with the SDK's scrollbar over its right edge, where the rows
 * leave room for it. The SDK sizes the bar from one row height, and rows here
 * run one or two lines, so [typicalRowPx] (LP3 px) is an estimate: the bar is
 * close, not exact.
 */
@Composable
fun SlowList(
    state: LazyListState,
    typicalRowPx: Int,
    modifier: Modifier = Modifier,
    content: LazyListScope.() -> Unit,
) {
    LightLazyScrollView(
        modifier = modifier,
        scrollBarPosition = LightScrollBarPosition.Inside,
        listState = state,
        uniformItemHeightGridUnits = typicalRowPx.lp3Dp() / 1f.gridUnitsAsDp(),
        content = content,
    )
}
