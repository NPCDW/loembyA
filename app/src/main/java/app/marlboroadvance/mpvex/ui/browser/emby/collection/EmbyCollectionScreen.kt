package app.marlboroadvance.mpvex.ui.browser.emby.collection

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.marlboroadvance.mpvex.domain.emby.displayTitle
import app.marlboroadvance.mpvex.presentation.Screen
import app.marlboroadvance.mpvex.presentation.components.pullrefresh.PullRefreshBox
import app.marlboroadvance.mpvex.presentation.components.pullrefresh.PullRefreshHint
import app.marlboroadvance.mpvex.ui.browser.emby.EmbyDetailScreen
import app.marlboroadvance.mpvex.ui.browser.emby.EmbyViewModel
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyImage
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbySkeletonList
import app.marlboroadvance.mpvex.ui.browser.emby.components.LocalEmbyImageServer
import app.marlboroadvance.mpvex.ui.utils.LocalBackStack
import kotlinx.serialization.Serializable

@Serializable
object EmbyCollectionScreen : Screen {
  @Composable override fun Content() { CollectionBrowser() }
}

@Serializable
data class EmbyCollectionItemsScreen(val collectionId: String, val title: String) : Screen {
  @Composable override fun Content() { CollectionBrowser(collectionId, title) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CollectionBrowser(collectionId: String? = null, title: String = "合集") {
  val app = LocalContext.current.applicationContext as Application
  val vm: EmbyCollectionViewModel = viewModel(factory = EmbyCollectionViewModel.factory(app))
  val embyVm: EmbyViewModel = viewModel(factory = EmbyViewModel.factory(app))
  val server by embyVm.currentServer.collectAsState()
  val collectionsRoute = collectionId == null
  val rows by (if (collectionsRoute) vm.collections else vm.items).collectAsState()
  val loadingState = if (collectionsRoute) vm.listLoading else vm.itemsLoading
  val isLoading by loadingState.collectAsState()
  val error by vm.error.collectAsState()
  val backStack = LocalBackStack.current

  fun refresh() {
    server?.let { activeServer ->
      if (collectionId == null) {
        vm.loadCollections(activeServer, force = true)
      } else {
        vm.loadItems(activeServer, collectionId)
      }
    }
  }
  LaunchedEffect(server, collectionId) { refresh() }

  CompositionLocalProvider(LocalEmbyImageServer provides server) {
    Scaffold(topBar = {
      TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = {
          IconButton(onClick = { backStack.removeLastOrNull() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
          }
        },
      )
    }) { padding ->
      PullRefreshBox(
        isRefreshing = server != null && isLoading,
        onRefresh = { if (!loadingState.value) refresh() },
        modifier = Modifier.fillMaxSize().padding(padding),
        enabled = server != null,
      ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
          error?.let { message ->
            item(key = "error") {
              Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(message, color = MaterialTheme.colorScheme.error)
                if (server != null && rows.isEmpty() && !isLoading) PullRefreshHint()
              }
            }
          }
          when {
            server == null -> item(key = "no-server") {
              Text("请先选择服务器。", modifier = Modifier.padding(16.dp))
            }
            isLoading && rows.isEmpty() -> item(key = "loading") {
              EmbySkeletonList(itemCount = 6)
            }
            rows.isEmpty() && error == null -> item(key = "empty") {
              Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("暂无内容，请在桌面端维护后刷新。")
                PullRefreshHint()
              }
            }
            else -> items(rows, key = { it.Id ?: it.hashCode().toString() }) { item ->
              ListItem(
                modifier = Modifier.clickable {
                  item.Id?.let { id ->
                    val destination = if (collectionsRoute) {
                      EmbyCollectionItemsScreen(id, item.Name.orEmpty())
                    } else {
                      EmbyDetailScreen(id, item.displayTitle())
                    }
                    backStack.add(destination)
                  }
                },
                headlineContent = { Text(item.displayTitle(), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                supportingContent = {
                  val subtitle = if (collectionsRoute) {
                    "${item.ChildCount ?: 0} 项"
                  } else {
                    listOfNotNull(item.ProductionYear?.toString(), item.Type).joinToString(" · ")
                  }
                  Text(subtitle)
                },
                leadingContent = {
                  EmbyImage(
                    url = server?.let { embyVm.imageUrl(it, item, "Primary", 180) },
                    contentDescription = item.Name,
                    modifier = Modifier.size(48.dp, 64.dp),
                  )
                },
              )
            }
          }
        }
      }
    }
  }
}
