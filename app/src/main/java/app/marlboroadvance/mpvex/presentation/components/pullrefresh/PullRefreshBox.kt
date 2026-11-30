package app.marlboroadvance.mpvex.presentation.components.pullrefresh

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import app.marlboroadvance.mpvex.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Use this overload when the screen already exposes the lifetime of its refresh request. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PullRefreshBox(
  isRefreshing: Boolean,
  onRefresh: () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  content: @Composable BoxScope.() -> Unit,
) {
  val state = rememberPullToRefreshState()
  val refreshLabel = stringResource(R.string.pull_to_refresh_action)
  val canRefresh = enabled && !isRefreshing
  PullToRefreshBox(
    modifier = modifier.semantics {
      if (canRefresh) {
        customActions = listOf(CustomAccessibilityAction(refreshLabel) {
          onRefresh()
          true
        })
      }
    },
    isRefreshing = isRefreshing,
    onRefresh = { if (canRefresh) onRefresh() },
    state = state,
    enabled = enabled,
    indicator = {
      PullToRefreshDefaults.IndicatorBox(
        state = state,
        isRefreshing = isRefreshing,
        modifier = Modifier.align(Alignment.TopCenter),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
      ) {
        if (isRefreshing) {
          LoadingIndicator(color = MaterialTheme.colorScheme.primary)
        } else {
          LoadingIndicator(
            progress = { state.distanceFraction.coerceIn(0f, 1f) },
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }
    },
    content = content,
  )
}

@Composable
fun PullRefreshBox(
  isRefreshing: MutableState<Boolean>,
  onRefresh: suspend () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  listState: LazyListState? = null,
  delayAfterRefresh: Long = 800L,
  content: @Composable BoxScope.() -> Unit,
) {
  val atTop by remember(listState) {
    derivedStateOf { listState?.canScrollBackward != true }
  }
  SuspendedPullRefreshBox(isRefreshing, onRefresh, modifier, enabled && atTop, delayAfterRefresh, content)
}

@Composable
fun PullRefreshGridBox(
  isRefreshing: MutableState<Boolean>,
  onRefresh: suspend () -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  gridState: LazyGridState? = null,
  delayAfterRefresh: Long = 800L,
  content: @Composable BoxScope.() -> Unit,
) {
  val atTop by remember(gridState) {
    derivedStateOf { gridState?.canScrollBackward != true }
  }
  SuspendedPullRefreshBox(isRefreshing, onRefresh, modifier, enabled && atTop, delayAfterRefresh, content)
}

@Composable
private fun SuspendedPullRefreshBox(
  isRefreshing: MutableState<Boolean>,
  onRefresh: suspend () -> Unit,
  modifier: Modifier,
  enabled: Boolean,
  delayAfterRefresh: Long,
  content: @Composable BoxScope.() -> Unit,
) {
  val scope = rememberCoroutineScope()
  PullRefreshBox(
    isRefreshing = isRefreshing.value,
    onRefresh = {
      scope.launch {
        if (!enabled || isRefreshing.value) return@launch
        isRefreshing.value = true
        try {
          onRefresh()
          delay(delayAfterRefresh)
        } finally {
          isRefreshing.value = false
        }
      }
    },
    modifier = modifier,
    enabled = enabled,
    content = content,
  )
}

/** Gives a static state panel a scroll source without reducing its viewport height. */
@Composable
fun PullRefreshStateContent(
  modifier: Modifier = Modifier,
  content: @Composable BoxScope.() -> Unit,
) {
  BoxWithConstraints(modifier.fillMaxSize()) {
    Box(
      modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
      content = content,
    )
  }
}

@Composable
fun PullRefreshHint(modifier: Modifier = Modifier) {
  Text(
    text = stringResource(R.string.pull_to_refresh_hint),
    modifier = modifier,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
  )
}
