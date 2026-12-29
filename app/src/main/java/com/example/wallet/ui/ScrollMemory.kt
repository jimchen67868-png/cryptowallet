package com.example.wallet.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*

/** Scroll positions held for the life of the app process, so they survive the lock screen. */
private val pagePositions = HashMap<Int, Int>()
private val listPositions = HashMap<Int, Pair<Int, Int>>()

@Composable
fun keptScroll(): ScrollState {
    val key = currentCompositeKeyHash
    val state = remember(key) { ScrollState(pagePositions[key] ?: 0) }
    DisposableEffect(state) { onDispose { pagePositions[key] = state.value } }
    return state
}

@Composable
fun keptListState(): LazyListState {
    val key = currentCompositeKeyHash
    val state = remember(key) {
        val (index, offset) = listPositions[key] ?: (0 to 0)
        LazyListState(index, offset)
    }
    DisposableEffect(state) { onDispose { listPositions[key] = state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset } }
    return state
}
