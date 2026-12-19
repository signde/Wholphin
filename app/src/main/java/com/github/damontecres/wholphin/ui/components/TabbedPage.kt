package com.github.damontecres.wholphin.ui.components

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.github.damontecres.wholphin.services.BackdropService
import com.github.damontecres.wholphin.services.RememberedTabService
import com.github.damontecres.wholphin.services.UserPreferencesService
import com.github.damontecres.wholphin.ui.launchIO
import com.github.damontecres.wholphin.ui.util.ResStringProvider
import com.github.damontecres.wholphin.ui.util.StringProvider
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import timber.log.Timber
import java.util.SortedMap

@HiltViewModel(assistedFactory = TabViewModel.Factory::class)
class TabViewModel
    @AssistedInject
    constructor(
        val userPreferencesService: UserPreferencesService,
        private val rememberedTabService: RememberedTabService,
        private val backdropService: BackdropService,
        @param:Assisted private val itemId: String,
        @param:Assisted private val tabCount: Int,
    ) : ViewModel() {
        @AssistedFactory
        interface Factory {
            fun create(
                itemId: String,
                tabCount: Int,
            ): TabViewModel
        }

        private val _state = MutableStateFlow<Int>(UNSET)
        val state: StateFlow<Int> = _state

        val isShowClock =
            userPreferencesService.flow.map { it.appPreferences.interfacePreferences.showClock }

        init {
            viewModelScope.launchIO {
                val startingTab =
                    if (shouldRememberTabs()) {
                        Timber.v("Getting remembered tab for %s", itemId)
                        try {
                            rememberedTabService
                                .getRememberedTab(itemId)
                                ?.coerceIn(0..<tabCount)
                        } catch (ex: Exception) {
                            Timber.e(ex, "Error getting tab for %s", itemId)
                            null
                        } ?: 0
                    } else {
                        0
                    }
                _state.value = startingTab
            }
        }

        private suspend fun shouldRememberTabs(): Boolean =
            userPreferencesService
                .getCurrent()
                .appPreferences.interfacePreferences.rememberSelectedTab

        fun updateSelectedTabIndex(tabIndex: Int) {
            _state.value = tabIndex
            viewModelScope.launchIO {
                backdropService.clearBackdrop()
                if (shouldRememberTabs()) {
                    Timber.v("Saving remembered tab for %s: %s", itemId, tabIndex)
                    rememberedTabService.saveRememberedTab(itemId, tabIndex)
                }
            }
        }
    }

val LocalTabsInHeader = compositionLocalOf { false }

data class TabDetails(
    val title: StringProvider,
    val tabFocusRequester: FocusRequester = FocusRequester(),
    val contentFocusRequester: FocusRequester = FocusRequester(),
    val bringIntoViewRequester: BringIntoViewRequester = BringIntoViewRequester(),
    val useHeaderSpace: Boolean = false,
) {
    constructor(
        @StringRes stringResId: Int,
        useHeaderSpace: Boolean = false,
    ) : this(ResStringProvider(stringResId), useHeaderSpace = useHeaderSpace)
}

const val UNSET = -1234

/**
 * A page showing multiple tabs
 *
 * This handles remembering the selected tabs via [TabViewModel] if needed
 */
@Composable
fun TabbedPage(
    itemId: String,
    tabs: List<TabDetails>,
    modifier: Modifier = Modifier,
    showTabs: Boolean = true,
    viewModel: TabViewModel =
        hiltViewModel<TabViewModel, TabViewModel.Factory>(
            key = "$itemId-${tabs.size}",
            creationCallback = { it.create(itemId, tabs.size) },
        ),
    tabContent: @Composable (Int, TabDetails) -> Unit,
) {
    val selectedTabIndex by viewModel.state.collectAsState()
    val isShowClock by viewModel.isShowClock.collectAsState(true)
    TabbedPage(
        selectedTabIndex = selectedTabIndex,
        tabs = tabs,
        updateSelectedTabIndex = viewModel::updateSelectedTabIndex,
        isShowClock = isShowClock,
        modifier = modifier,
        showTabs = showTabs,
        tabContent = tabContent,
    )
}

@Composable
fun TabbedPage(
    selectedTabIndex: Int,
    tabs: List<TabDetails>,
    updateSelectedTabIndex: (Int) -> Unit,
    isShowClock: Boolean,
    modifier: Modifier = Modifier,
    showTabs: Boolean = true,
    tabContent: @Composable (Int, TabDetails) -> Unit,
) {
    val endPadding =
        remember(isShowClock) {
            if (isShowClock) {
                184.dp
            } else {
                0.dp
            }
        }
    Column(
        modifier = modifier,
    ) {
        val tabsInHeader = tabs.getOrNull(selectedTabIndex)?.useHeaderSpace == true
        // Keep the logo anchored when focus leaves the first row and the tabs collapse.
        Column(modifier = if (tabsInHeader) Modifier.heightIn(min = HeaderUtils.topPadding) else Modifier) {
            AnimatedVisibility(
                showTabs,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                TabRow(
                    selectedTabIndex = selectedTabIndex,
                    modifier =
                        Modifier.padding(
                            top = 16.dp,
                            bottom = if (tabsInHeader) 7.dp else 16.dp,
                            end = endPadding,
                        ),
                    tabs = tabs,
                    onClick = updateSelectedTabIndex,
                )
            }
        }
        selectedTabIndex.let { tabIndex ->
            if (tabIndex in tabs.indices) {
                CompositionLocalProvider(LocalTabsInHeader provides tabsInHeader) {
                    tabContent.invoke(tabIndex, tabs[tabIndex])
                }
            } else {
                DelayedLoadingPage(focusEnabled = false)
            }
        }
    }
}

@Composable
fun <T> KeyedTabbedPage(
    selectedTabKey: T,
    tabs: SortedMap<T, TabDetails>,
    updateSelectedTabKey: (T) -> Unit,
    isShowClock: Boolean,
    modifier: Modifier = Modifier,
    showTabs: Boolean = true,
    tabContent: @Composable (T, TabDetails) -> Unit,
) {
    val endPadding =
        remember(isShowClock) {
            if (isShowClock) {
                184.dp
            } else {
                0.dp
            }
        }
    Column(
        modifier = modifier,
    ) {
        AnimatedVisibility(
            showTabs,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            KeyedTabRow(
                selectedTabKey = selectedTabKey,
                modifier =
                    Modifier
                        .padding(top = 16.dp, bottom = 16.dp, end = endPadding),
                tabs = tabs,
                onClick = updateSelectedTabKey,
            )
        }
        AnimatedContent(
            targetState = selectedTabKey,
            transitionSpec = {
                (fadeIn(animationSpec = tween(300, delayMillis = 100)))
                    .togetherWith(fadeOut(animationSpec = tween(200)))
            },
        ) { tabKey ->
            val tab = tabs[tabKey]
            if (tab != null) {
                tabContent.invoke(tabKey, tab)
            } else {
                DelayedLoadingPage(focusEnabled = false)
            }
        }
    }
}
