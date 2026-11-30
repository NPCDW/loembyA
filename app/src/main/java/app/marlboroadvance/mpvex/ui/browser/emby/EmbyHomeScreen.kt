package app.marlboroadvance.mpvex.ui.browser.emby

import androidx.compose.runtime.CompositionLocalProvider

import app.marlboroadvance.mpvex.ui.browser.emby.components.LocalEmbyImageServer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import app.marlboroadvance.mpvex.R
import app.marlboroadvance.mpvex.database.repository.EmbyServerLoadState
import app.marlboroadvance.mpvex.domain.emby.EmbyItem
import app.marlboroadvance.mpvex.domain.emby.EmbyTicks
import app.marlboroadvance.mpvex.domain.emby.LibraryOrdering
import app.marlboroadvance.mpvex.preferences.BrowserPreferences
import app.marlboroadvance.mpvex.preferences.preference.collectAsState
import app.marlboroadvance.mpvex.ui.browser.LocalNavigationBarHeight
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyLibraryCard
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyLibraryVisibilityMenu
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyPosterCard
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbySectionHeader
import app.marlboroadvance.mpvex.ui.browser.emby.components.OopsErrorAnimation
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbySkeletonHome
import app.marlboroadvance.mpvex.ui.browser.emby.components.EmbyWideCard
import app.marlboroadvance.mpvex.ui.browser.emby.discover.SimilarRecommendationViewModel
import app.marlboroadvance.mpvex.presentation.components.pullrefresh.PullRefreshBox
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Emby 首页。
 *
 * 结构参照 Emby 官方客户端：
 * 1. 顶部横向媒体库卡片（电影 / 剧集 / 音乐 …）
 * 2. 继续观看（横向宽卡片）
 * 3. 最新加入（横向海报卡片）
 *
 * 交互约定：**单击直接播放，长按查看媒体详情**。
 *
 * @param onOpenLibrary 点击媒体库入口（下钻到库内）
 * @param onOpenDetail 长按媒体项：打开详情页
 * @param onBackToServers 返回服务器列表
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmbyHomeScreen(
  onOpenLibrary: (EmbyItem) -> Unit,
  onOpenDetail: (EmbyItem) -> Unit,
  onBackToServers: () -> Unit,
) {
  val context = LocalContext.current
  val viewModel: EmbyViewModel = viewModel(
    factory = EmbyViewModel.factory(context.applicationContext as android.app.Application),
  )

  // 「随便看看」使用服务器随机推荐。
  val mixViewModel: SimilarRecommendationViewModel = viewModel(
    factory = SimilarRecommendationViewModel.factory(
      context.applicationContext as android.app.Application,
    ),
  )
  val mixItems by mixViewModel.mix.collectAsState()

  val server by viewModel.currentServer.collectAsState()
  CompositionLocalProvider(LocalEmbyImageServer provides server) {
  LaunchedEffect(viewModel) { viewModel.refreshHome() }
  val serverConfigState by viewModel.serverLoadState.collectAsState()
  val libraries by viewModel.libraries.collectAsState()
  val resumeItems by viewModel.resumeItems.collectAsState()
  val latestItems by viewModel.latestItems.collectAsState()
  val isLoading by viewModel.isLoading.collectAsState()
  val error by viewModel.error.collectAsState()

  // 从播放器 / 详情页回到首页时重拉「继续观看」。
  // 播放器是**另一个 Activity**，首页这层 Composable 在播放期间并不销毁 ⇒ `LaunchedEffect`
  // 不会重跑；而播放进度是异步落到服务器的 ⇒ 不补这一下，退回来看到的还是进去之前那条
  // 旧进度（「刚看完的片子还在原来的位置」）。延迟 800ms 与详情页同口径：等播放器退出时
  // 那次 Stopped 先落库再拉。去抖在 ViewModel 侧（刚整页拉过就不再问）。
  val homeLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
  val homeRefreshScope = rememberCoroutineScope()
  androidx.compose.runtime.DisposableEffect(homeLifecycleOwner) {
    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
      if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        homeRefreshScope.launch {
          kotlinx.coroutines.delay(800)
          viewModel.refreshResumeQuietly()
        }
      }
    }
    homeLifecycleOwner.lifecycle.addObserver(observer)
    onDispose { homeLifecycleOwner.lifecycle.removeObserver(observer) }
  }

  // ── 下拉刷新 ──
  // 首页是「媒体库 + 继续观看 + 最新加入」三块的组合，服务端上新了片子不会自己冒出来，
  // 所以要给用户一个手动重拉的入口。刷新期间转圈一直转到这批请求真的回来（refreshHomeAndWait），
  // 否则手指一松动画就没了，看不出到底刷没刷。
  val isRefreshing = remember { mutableStateOf(false) }
  // 只有列表停在顶部时才允许下拉刷新：滚到中间往下拉，列表自己会往上滚，不该触发刷新
  val homeListState = rememberLazyListState()

  // 独立保存继续观看的横向位置，并在刷新开始时回顶。
  // PullRefreshCore 的收尾延时只用于转圈观感，不应推迟列表回位。
  val resumeRowState = rememberLazyListState()
  LaunchedEffect(isRefreshing.value) {
    if (isRefreshing.value) resumeRowState.scrollToItem(0)
  }
  // 静默刷新（从播放器返回、onResume 补拉那种）不走 isRefreshing，靠「第一条换了」兜住。
  // ⚠️ 只拿「第一条的 Id」当 key，不做整表 —— 否则列表里任何一条的进度更新都会把用户
  //    正在横滑的位置弹回去。
  val resumeLeadId = resumeItems.firstOrNull()?.Id
  LaunchedEffect(resumeLeadId) {
    if (resumeLeadId != null) resumeRowState.scrollToItem(0)
  }

  // ── 媒体库的置顶 / 顺序号 ──
  // 两条偏好都按服务器分开存，切换服务器时各用各的；用 serverId（没服务器时取 0）
  // 当 remember 的键，切服务器会重新取到那个服务器自己的偏好。
  val browserPreferences = koinInject<BrowserPreferences>()
  val serverId = server?.id ?: 0L

  val pinsPreference = remember(serverId) { browserPreferences.embyLibraryPins(serverId) }
  val numbersPreference = remember(serverId) { browserPreferences.embyLibraryNumbers(serverId) }
  val hiddenPreference = remember(serverId) { browserPreferences.embyHiddenLibraries(serverId) }
  val pinsRaw by pinsPreference.collectAsState()
  val numbersRaw by numbersPreference.collectAsState()
  val hiddenRaw by hiddenPreference.collectAsState()
  val pins = remember(pinsRaw) { LibraryOrdering.parsePins(pinsRaw) }
  val numbers = remember(numbersRaw) { LibraryOrdering.parseNumbers(numbersRaw) }
  // 「隐藏」与置顶用同一种序列化（逗号分隔的库 Id）—— 两者本来就是同一形状的数据
  val hiddenIds = remember(hiddenRaw) { LibraryOrdering.parsePins(hiddenRaw).toSet() }
  // 显示顺序 = 置顶优先，其次序号（规则见 LibraryOrdering 的类注释）
  val orderedLibraries = remember(libraries, pins, numbers) {
    LibraryOrdering.sortLibraries(libraries, pins, numbers)
  }
  // 首页那一眼真正要摆出来的：全部有序库 **减去**被隐藏的。
  // 只有卡片行过滤隐藏库，显示菜单仍列出全部库。
  val visibleLibraries = remember(orderedLibraries, hiddenIds) {
    orderedLibraries.filterNot { it.Id != null && it.Id in hiddenIds }
  }

  // 新出现的媒体库（服务端新加了库 / 换了服务器）补一个序号，落在队尾。
  // 只在真的缺号时才写盘，避免每次重组都往偏好里塞一遍同样的值。
  LaunchedEffect(libraries, serverId) {
    if (serverId == 0L || libraries.isEmpty()) return@LaunchedEffect
    val current = LibraryOrdering.parseNumbers(numbersPreference.get())
    val updated = LibraryOrdering.ensureNumbers(libraries.mapNotNull { it.Id }, current)
    if (updated != current) {
      numbersPreference.set(LibraryOrdering.serializeNumbers(updated))
    }
  }

  // Keep home sampling after the core home requests; refreshing this row remains an explicit action.
  LaunchedEffect(serverId) {
    val current = server ?: return@LaunchedEffect
    if (serverId == 0L) return@LaunchedEffect
    viewModel.awaitHomeLoaded()
    mixViewModel.loadMix(current)
  }

  Column(modifier = Modifier.fillMaxSize()) {
    TopAppBar(
      navigationIcon = {
        IconButton(onClick = onBackToServers) {
          Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.app_back_to_servers))
        }
      },
      title = {
        Column {
          Text(
            text = server?.name ?: "Emby",
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (server != null && server?.isLoggedIn != true) {
            Text(
              text = "未登录",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
              maxLines = 1,
            )
          }
        }
      },
    )

    PullRefreshBox(
      isRefreshing = isRefreshing,
      onRefresh = { viewModel.refreshHomeAndWait() },
      modifier = Modifier.fillMaxSize(),
      enabled = !isLoading,
      listState = homeListState,
    ) {
      if (isLoading && libraries.isEmpty() && error == null) {
        EmbySkeletonHome()
      } else {
        val currentServer = server
        val readyServers = serverConfigState as? EmbyServerLoadState.Ready
        LazyColumn(
          state = homeListState,
          modifier = Modifier.fillMaxSize(),
          contentPadding = PaddingValues(bottom = LocalNavigationBarHeight.current + 16.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          when {
            error != null && libraries.isEmpty() -> item {
              ClassicPullRefreshEmptyState(message = error ?: "加载失败", isError = true)
            }

            currentServer == null -> item {
              ClassicPullRefreshEmptyState(
                message = if (readyServers?.servers?.isNotEmpty() == true) {
                  stringResource(R.string.emby_shared_no_usable_server)
                } else {
                  stringResource(R.string.emby_shared_empty)
                },
                buttonText = stringResource(R.string.app_nav_servers),
                onAction = onBackToServers,
              )
            }

            orderedLibraries.isEmpty() && resumeItems.isEmpty() && latestItems.isEmpty() && mixItems.isEmpty() -> item {
              ClassicPullRefreshEmptyState(message = "这个服务器上还没有可显示的媒体")
            }

            else -> {
              // 全部隐藏时仍保留标题和显示菜单，方便重新勾选。
              if (orderedLibraries.isNotEmpty()) {
                item(key = "libraries-header") {
                  var visibilityMenuExpanded by remember { mutableStateOf(false) }
                  EmbySectionHeader(
                    title = stringResource(R.string.emby_section_libraries),
                    modifier = Modifier.padding(top = 10.dp),
                    action = {
                      Box {
                        SectionActionPill(onClick = { visibilityMenuExpanded = true }) {
                          Text(stringResource(R.string.emby_library_visibility))
                        }
                        EmbyLibraryVisibilityMenu(
                          expanded = visibilityMenuExpanded,
                          libraries = orderedLibraries,
                          hiddenIds = hiddenIds,
                          onToggle = { id ->
                            val next = if (id in hiddenIds) hiddenIds - id else hiddenIds + id
                            hiddenPreference.set(LibraryOrdering.serializePins(next.toList()))
                          },
                          onSelectAll = { hiddenPreference.set("") },
                          onDeselectAll = {
                            hiddenPreference.set(LibraryOrdering.serializePins(orderedLibraries.mapNotNull { it.Id }))
                          },
                          onDismissRequest = { visibilityMenuExpanded = false },
                        )
                      }
                    },
                  )
                }
              }
              if (visibleLibraries.isNotEmpty()) {
                item(key = "libraries-row") {
                  LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                  ) {
                    items(visibleLibraries, key = { it.Id ?: it.Name ?: "" }) { library ->
                      val libraryName = library.Name ?: "媒体库"
                      EmbyLibraryCard(
                        name = libraryName,
                        itemCount = library.ChildCount,
                        imageUrl = viewModel.imageUrl(currentServer, library, "Primary", 300),
                        icon = libraryIcon(library.CollectionType),
                        // 置顶的在卡片右上角钉一枚小图钉，用户一眼能看出哪两个被钉住了
                        pinned = library.Id != null && library.Id in pins,
                        onClick = { onOpenLibrary(library) },
                        // 长按 = 弹出操作框（扫描媒体库等）。扫描是作用在服务器上的异步任务、
                        // 发出去撤不回来，所以不直接执行，先让用户确认
                      )
                    }
                  }
                }
              }

              if (resumeItems.isNotEmpty()) {
                item {
                  EmbySectionHeader(title = stringResource(R.string.emby_section_resume))
                  LazyRow(
                    state = resumeRowState,
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                  ) {
                    items(resumeItems, key = { it.Id ?: it.Name ?: "" }) { item ->
                      EmbyWideCard(
                        title = viewModel.displayTitle(item),
                        contentDescription = item.Name,
                        subtitle = item.SeriesName ?: item.ProductionYear?.toString(),
                        imageUrl = viewModel.imageUrl(currentServer, item, "Backdrop", 640),
                        fallbackImageUrl = viewModel.imageUrl(currentServer, item, "Primary", 640),
                        progress = playbackProgress(item),
                        remainingText = remainingLabel(item),
                        // 单击是进详情页而非直接播放，去掉居中的播放三角，避免误导
                        showPlayButton = false,
                        isFavorite = item.UserData?.IsFavorite == true,
                        // 单击进入详情页，播放由详情页发起
                        onClick = { onOpenDetail(item) },
                        // 长按 → 从「继续观看」移除（清服务器播放位置 + 本机列表摘掉）
                      )
                    }
                  }
                }
              }

              if (latestItems.isNotEmpty()) {
                item {
                  EmbySectionHeader(title = stringResource(R.string.emby_section_latest))
                  LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                  ) {
                    items(latestItems, key = { it.Id ?: it.Name ?: "" }) { item ->
                      EmbyPosterCard(
                        title = viewModel.displayTitle(item),
                        contentDescription = item.Name,
                        subtitle = item.ProductionYear?.toString(),
                        imageUrl = viewModel.imageUrl(currentServer, item, "Primary", 480),
                        // 单集等条目可能没有 Primary（海报），回退到 Thumb（剧照/缩略图）
                        fallbackImageUrl = viewModel.imageUrl(currentServer, item, "Thumb", 480),
                        progress = playbackProgress(item),
                        isFavorite = item.UserData?.IsFavorite == true,
                        // 单击进入详情页，播放由详情页发起
                        onClick = { onOpenDetail(item) },
                      )
                    }
                  }
                }
              }

              // 「随便看看」：即混的一批，不占独立页也能有点击。
              // 放在「最新加入」下面 —— 那块是「刚出的新片」，这块是「点开就有惊喜」，
              // 语义不重复。整块只给一行横滑，点卡片进详情，点标题右侧按钮换一批。
              if (mixItems.isNotEmpty()) {
                item {
                  EmbySectionHeader(
                    title = stringResource(R.string.emby_section_mix),
                    action = {
                      SectionActionPill(onClick = { mixViewModel.loadMix(currentServer) }) {
                        Text(stringResource(R.string.emby_action_refresh_batch))
                      }
                    },
                  )
                  LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                  ) {
                    items(mixItems, key = { it.Id ?: it.hashCode().toString() }) { item ->
                      EmbyPosterCard(
                        title = viewModel.displayTitle(item),
                        contentDescription = item.Name,
                        subtitle = item.ProductionYear?.toString() ?: item.Type,
                        imageUrl = viewModel.imageUrl(currentServer, item, "Primary", 480),
                        fallbackImageUrl = viewModel.imageUrl(currentServer, item, "Thumb", 480),
                        progress = playbackProgress(item),
                        isFavorite = item.UserData?.IsFavorite == true,
                        onClick = { onOpenDetail(item) },
                      )
                    }
                  }
                }
              }
            }
          }
        }
      }
    }

  }
  }
}

// playbackProgress / remainingLabel 已抽到同包 EmbyItemProgress.kt（首页与媒体库共用一份）。

/** 按媒体库类型挑选图标 */
private fun libraryIcon(collectionType: String?): ImageVector = when (collectionType) {
  "tvshows" -> Icons.Default.Tv
  else -> Icons.Default.PhotoLibrary
}

/**
 * 空态 / 错误态的通用占位（全 Emby 模块共用）。
 *
 * @param isError **true = 这是出错了**（连不上服务器、加载失败），不是「本来就没内容」。
 *   这两种情况外观必须分开：出错给 [OopsErrorAnimation] 动态指示牌，
 *   一眼就知道「这里坏了、可以重试」；单纯的空态仍然只给一个静态图标 ——
 *   给空态也挂 Oops 是在骗用户「你遇到问题了」。
 */
@Composable
fun EmbyEmptyState(
  message: String,
  buttonText: String,
  onAction: () -> Unit,
  modifier: Modifier = Modifier,
  isError: Boolean = false,
) {
  EmbyEmptyStateContent(message, modifier, isError) {
    Button(onClick = onAction) { Text(buttonText) }
  }
}

/** Full-page Classic states use the pull action; any button here is for a different action. */
@Composable
internal fun ClassicPullRefreshEmptyState(
  message: String,
  modifier: Modifier = Modifier,
  isError: Boolean = false,
  buttonText: String? = null,
  onAction: (() -> Unit)? = null,
) {
  EmbyEmptyStateContent(message, modifier, isError) {
    if (buttonText != null && onAction != null) {
      Button(onClick = onAction) { Text(buttonText) }
    }
  }
}

@Composable
private fun EmbyEmptyStateContent(
  message: String,
  modifier: Modifier,
  isError: Boolean,
  content: @Composable () -> Unit,
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(32.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    if (isError) {
      OopsErrorAnimation(
        modifier = Modifier.size(width = 128.dp, height = 132.dp),
        caption = "哎呀，出了点小问题",
      )
    } else {
      Icon(
        imageVector = Icons.Default.Dns,
        contentDescription = null,
        modifier = Modifier.size(64.dp),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Text(
      text = message,
      style = MaterialTheme.typography.bodyLarge,
      textAlign = TextAlign.Center,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    content()
  }
}

/** 列表里的错误横幅（有内容但某一页失败了）。同样给 Oops 指示牌，只是小一号。 */
@Composable
fun EmbyErrorBanner(
  message: String,
  onRetry: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    OopsErrorAnimation(
      modifier = Modifier
        .size(width = 112.dp, height = 116.dp)
        .padding(bottom = 8.dp),
      caption = "哎呀，出了点小问题",
    )
    Text(
      text = message,
      color = MaterialTheme.colorScheme.error,
      textAlign = TextAlign.Center,
    )
    Button(onClick = onRetry) {
      Text("重试")
    }
  }
}

/**
 * 分区标题右侧的小操作钮（「换一批」「媒体库显示」）。
 *
 * 形态：胶囊 + 主题色 12% 底 + 主题色文字，**无描边**。
 * - 不用描边钮（`OutlinedButton`）：在这个位置读起来像「一个带框的输入框」，
 *   细边线和旁边海报卡的边线互相打架，整行显得毛糙。
 * - 不用实心 `primary` 填充：那是主行动条的重量；分区标题旁边摆两块实心，
 *   「换一批」会比标题还抢眼。
 * - 12% 的主题色底足够让人看出「这是一块可点的东西」，又不至于压过标题。
 *
 * ⚠️ 弹窗里的「确定 / 取消」**不要**用这个 —— 那两处走 `TextButton`（平台惯例），
 * 早期把两者混成一个组件，结果是弹窗按钮像个分区工具。
 */
@Composable
private fun SectionActionPill(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  content: @Composable RowScope.() -> Unit,
) {
  Surface(
    onClick = onClick,
    modifier = modifier,
    shape = RoundedCornerShape(percent = 50),
    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
    contentColor = MaterialTheme.colorScheme.primary,
  ) {
    ProvideTextStyle(MaterialTheme.typography.labelLarge) {
      Row(
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
      )
    }
  }
}

/** 把 tick 时长转成「1小时23分」这类中文可读文本 */
fun formatDuration(ticks: Long?): String {
  val totalMinutes = EmbyTicks.ticksToSeconds(ticks ?: 0) / 60
  if (totalMinutes <= 0) return ""
  val hours = totalMinutes / 60
  val minutes = totalMinutes % 60
  return if (hours > 0) "${hours}小时${minutes}分" else "${minutes}分钟"
}
