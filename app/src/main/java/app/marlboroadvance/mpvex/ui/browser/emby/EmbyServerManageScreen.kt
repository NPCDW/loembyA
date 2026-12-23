package app.marlboroadvance.mpvex.ui.browser.emby

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import app.marlboroadvance.mpvex.R
import app.marlboroadvance.mpvex.database.repository.EmbyServerLoadState
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteOption
import app.marlboroadvance.mpvex.domain.emby.EmbyRouteSelection
import app.marlboroadvance.mpvex.domain.emby.EmbyServer
import app.marlboroadvance.mpvex.presentation.components.pullrefresh.PullRefreshBox
import app.marlboroadvance.mpvex.presentation.components.pullrefresh.PullRefreshStateContent
import app.marlboroadvance.mpvex.ui.browser.LocalNavigationBarHeight
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyServerIcon
import app.marlboroadvance.mpvex.ui.utils.LocalBackStack

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EmbyServerSelectionScreen(
  modifier: Modifier = Modifier,
  showBack: Boolean = true,
  onServerSelected: (() -> Unit)? = null,
) {
  val viewModel: EmbyServerSelectionViewModel = viewModel(factory = EmbyServerSelectionViewModel.factory())
  val rows by viewModel.rows.collectAsState()
  val state by viewModel.loadState.collectAsState()
  val iconServers = when (val loadState = state) {
    is EmbyServerLoadState.Ready -> loadState.servers
    is EmbyServerLoadState.Failed -> loadState.servers
    EmbyServerLoadState.Loading -> emptyList()
  }.associateBy { Triple(it.sourceKey, it.remoteId, it.sourceRevision) }
  val errorResource by viewModel.errorResource.collectAsState()
  val refreshing by viewModel.refreshing.collectAsState()
  val savingRoute by viewModel.savingRoute.collectAsState()
  val enabledChange by viewModel.enabledChange.collectAsState()
  val backStack = LocalBackStack.current
  val openServerHome = rememberServerHomeOpener()
  var infoRef by remember { mutableStateOf<EmbyServerRef?>(null) }
  val infoRow = rows.firstOrNull { it.ref == infoRef }
  LaunchedEffect(infoRow, state) {
    if (infoRow == null && state is EmbyServerLoadState.Ready) infoRef = null
  }
  val bottomInset = LocalNavigationBarHeight.current
  LaunchedEffect(viewModel) { viewModel.refreshServers() }
  Scaffold(
    modifier = modifier,
    containerColor = MaterialTheme.colorScheme.background,
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.emby_servers_title),
          style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold) },
        colors = TopAppBarDefaults.topAppBarColors(
          containerColor = MaterialTheme.colorScheme.background,
          scrolledContainerColor = MaterialTheme.colorScheme.background,
          navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
          titleContentColor = MaterialTheme.colorScheme.onBackground,
        ),
        navigationIcon = {
          if (showBack) IconButton(onClick = { backStack.removeLastOrNull() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.emby_servers_back))
          }
        },
      )
    },
  ) { padding ->
    PullRefreshBox(
      isRefreshing = refreshing,
      onRefresh = viewModel::refreshServers,
      modifier = Modifier.fillMaxSize().padding(padding),
    ) {
      if (state is EmbyServerLoadState.Loading || (state is EmbyServerLoadState.Failed && rows.isEmpty())) {
        PullRefreshStateContent(Modifier.padding(bottom = bottomInset)) {
          SharedServerLoadStatus(state, Modifier.align(Alignment.Center))
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxSize(),
          contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = bottomInset + 24.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          if (state is EmbyServerLoadState.Failed) item(key = "load-status") {
            SharedServerLoadStatus(state, Modifier.fillMaxWidth())
          }
          errorResource?.let { resource ->
            item(key = "selection-error") {
              Text(
                stringResource(resource),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
              )
            }
          }
          if (rows.isEmpty()) item(key = "empty") {
            Text(
              stringResource(R.string.emby_servers_empty),
              modifier = Modifier.padding(vertical = 32.dp),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          items(rows, key = { it.key }) { row ->
            ServerSelectionCard(
              row = row,
              enabledChange = enabledChange?.takeIf { it.ref == row.ref },
              onSelect = {
                viewModel.selectServerSnapshot(row)?.let { selected ->
                  if (onServerSelected != null) onServerSelected() else openServerHome(selected)
                }
              },
              onShowInfo = { infoRef = row.ref },
              server = iconServers[Triple(row.sourceKey, row.remoteId, row.sourceRevision)],
            )
          }
        }
      }
    }
  }
  if (infoRow != null) {
    ServerConnectionInfo(
      row = infoRow,
      ready = state is EmbyServerLoadState.Ready,
      savingRoute = savingRoute,
      saveFailed = errorResource == R.string.emby_servers_route_failed,
      enabledChange = enabledChange,
      onEnabledChange = { viewModel.setEnabled(infoRow, it) },
      onApply = { viewModel.applyRoute(infoRow, it) },
      onDismiss = { infoRef = null },
    )
  }
}

@Composable
private fun ServerSelectionCard(
  row: EmbyServerRow,
  enabledChange: ServerEnabledChange?,
  onSelect: () -> Unit,
  onShowInfo: () -> Unit,
  server: EmbyServer? = null,
) {
  Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer,
    contentColor = MaterialTheme.colorScheme.onSurface, modifier = Modifier.fillMaxWidth()) {
    Row(
      modifier = Modifier.fillMaxWidth()
        .clickable(enabled = row.canSelect && enabledChange?.saving != true, onClick = onSelect)
        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      EmbyServerIcon(row.sourceKey, row.iconUrl, Modifier.size(36.dp), server = server)
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(row.name.ifBlank { stringResource(R.string.emby_servers_unnamed) },
          style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp), fontWeight = FontWeight.Bold,
          maxLines = 1, overflow = TextOverflow.Ellipsis)
        val diagnostic = when {
          row.disabled -> R.string.emby_servers_disabled
          row.connectionError != null -> R.string.emby_servers_unavailable
          !row.canSelect -> R.string.emby_servers_not_verified
          else -> null
        }
        if (diagnostic != null) {
          Text(stringResource(diagnostic),
            color = if (row.disabled || row.connectionError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        enabledChange?.errorResource?.let {
          Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
      }
      if (enabledChange?.saving == true) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
      IconButton(onClick = onShowInfo) {
        Icon(Icons.Default.MoreVert, stringResource(R.string.emby_servers_connection_info), tint = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
  }
}

@Composable
private fun ServerConnectionInfo(
  row: EmbyServerRow,
  ready: Boolean,
  savingRoute: Boolean,
  saveFailed: Boolean,
  enabledChange: ServerEnabledChange?,
  onEnabledChange: (Boolean) -> Unit,
  onApply: (EmbyRouteSelection) -> Unit,
  onDismiss: () -> Unit,
) {
  var draft by remember(row.ref, row.routeSelection) { mutableStateOf(row.routeSelection) }
  val saving = savingRoute || enabledChange?.saving == true
  val canEdit = ready && !row.disabled
  val hasChanges = canEdit && draft != row.routeSelection
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.emby_servers_connection_info)) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(row.name, style = MaterialTheme.typography.titleMedium)
        ServerEnabledSwitch(row, ready, saving, enabledChange?.takeIf { it.ref == row.ref }, onEnabledChange)
        HorizontalDivider()
        ConnectionInfoField(R.string.emby_servers_current_line, row.currentLineName)
        ConnectionInfoField(
          R.string.emby_servers_reverse_proxy,
          if (row.usesNoReverseProxy) stringResource(R.string.emby_servers_no_reverse_proxy) else row.reverseProxyName,
        )
        ConnectionInfoField(R.string.emby_servers_reverse_url, row.reverseProxyUrl)
        ConnectionInfoField(R.string.emby_servers_effective_url, row.effectiveBaseUrl)
        if (!row.disabled && row.connectionError != null) {
          Text(row.connectionError, color = MaterialTheme.colorScheme.error)
        }
        if (canEdit) {
          HorizontalDivider()
          Text(stringResource(R.string.emby_servers_local_routes), style = MaterialTheme.typography.bodySmall)
          RouteChoice(R.string.emby_servers_choose_line, draft.lineId, row.lineOptions, enabled = !saving) {
            draft = draft.copy(lineId = it)
          }
          RouteChoice(
            R.string.emby_servers_choose_reverse_proxy, draft.reverseProxyId, row.reverseProxyOptions,
            enabled = !saving, allowDirect = true,
          ) { draft = draft.copy(reverseProxyId = it) }
          if (saveFailed) {
            Text(stringResource(R.string.emby_servers_route_failed), color = MaterialTheme.colorScheme.error)
          }
        }
      }
    },
    dismissButton = if (hasChanges) {
      { TextButton(onClick = onDismiss) { Text(stringResource(R.string.emby_servers_close)) } }
    } else null,
    confirmButton = {
      if (hasChanges) {
        TextButton(onClick = { onApply(draft) }, enabled = !saving) {
          Text(stringResource(R.string.emby_servers_apply_route))
        }
      } else {
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.emby_servers_close)) }
      }
    },
  )
}

@Composable
private fun ServerEnabledSwitch(
  row: EmbyServerRow,
  ready: Boolean,
  saving: Boolean,
  change: ServerEnabledChange?,
  onEnabledChange: (Boolean) -> Unit,
) {
  val canToggle = ready && !saving && !row.needsDesktopLogin
  Row(
    modifier = Modifier.fillMaxWidth().toggleable(
      value = !row.disabled,
      role = Role.Switch,
      enabled = canToggle,
      onValueChange = onEnabledChange,
    ),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(stringResource(R.string.emby_servers_enabled), style = MaterialTheme.typography.bodyLarge)
      val hint = when {
        !ready -> R.string.emby_servers_not_verified
        row.needsDesktopLogin -> R.string.emby_servers_login_required
        else -> R.string.emby_servers_enabled_shared
      }
      Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
    }
    Box(Modifier.width(52.dp).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
      if (change?.saving == true) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
      } else {
        Switch(checked = !row.disabled, onCheckedChange = null, enabled = canToggle)
      }
    }
  }
  change?.errorResource?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun RouteChoice(
  label: Int,
  selection: String?,
  options: List<EmbyRouteOption>,
  enabled: Boolean,
  allowDirect: Boolean = false,
  onSelect: (String?) -> Unit,
) {
  var expanded by remember { mutableStateOf(false) }
  val followShared = stringResource(R.string.emby_servers_follow_shared)
  val noReverseProxy = stringResource(R.string.emby_servers_no_reverse_proxy)
  val unnamed = stringResource(R.string.emby_servers_route_unnamed)
  val selectedLabel = when (selection) {
    null -> followShared
    EmbyRouteSelection.NO_REVERSE_PROXY -> noReverseProxy
    else -> options.firstOrNull { it.id == selection }?.name?.ifBlank { unnamed }
      ?: stringResource(R.string.emby_servers_none)
  }
  Column {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    Box {
      OutlinedButton(onClick = { expanded = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
        Text(selectedLabel, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
      }
      DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
        fun choose(id: String?) {
          expanded = false
          onSelect(id)
        }
        RouteChoiceItem(followShared, selection == null, enabled = true, onClick = { choose(null) })
        if (allowDirect) {
          val direct = EmbyRouteSelection.NO_REVERSE_PROXY
          RouteChoiceItem(noReverseProxy, selection == direct, enabled = true, onClick = { choose(direct) })
        }
        options.forEach { option ->
          RouteChoiceItem(option.name.ifBlank { unnamed }, selection == option.id, option.available) {
            choose(option.id)
          }
        }
      }
    }
  }
}

@Composable
private fun RouteChoiceItem(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
  DropdownMenuItem(
    text = { Text(label) },
    onClick = onClick,
    enabled = enabled,
    leadingIcon = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
  )
}

@Composable
private fun ConnectionInfoField(label: Int, value: String) {
  Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium)
    Text(value.ifBlank { stringResource(R.string.emby_servers_none) }, style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
private fun SharedServerLoadStatus(state: EmbyServerLoadState, modifier: Modifier = Modifier) {
  Column(
    modifier = modifier.padding(24.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    when (state) {
      EmbyServerLoadState.Loading -> {
        Text(stringResource(R.string.emby_shared_loading), color = MaterialTheme.colorScheme.onSurface)
      }
      is EmbyServerLoadState.Failed -> {
        Text(
          stringResource(R.string.emby_shared_load_failed),
          color = MaterialTheme.colorScheme.onSurface,
          style = MaterialTheme.typography.titleMedium,
        )
        Text(
          stringResource(embyPostgresErrorResource(state.reason)),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(vertical = 12.dp),
        )
      }
      is EmbyServerLoadState.Ready -> Unit
    }
  }
}
