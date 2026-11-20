package mobi.giza.compose.ui.composable

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBackIosNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.TravelExplore
import androidx.compose.material.icons.filled.YoutubeSearchedFor
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBar
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import mobi.giza.compose.repository.NostrRepository
import mobi.giza.compose.repository.SearchRepository
import mobi.giza.compose.ui.composable.navigation.routes.NostrEventDetailRoute
import mobi.giza.compose.ui.composable.navigation.routes.Route
import mobi.giza.compose.ui.composable.navigation.routes.SearchResultRoute
import mobi.giza.compose.ui.composable.widgets.profile.ProfileAvatar
import mobi.giza.compose.ui.composable.widgets.profile.ProfileColor
import mobi.giza.compose.ui.theme.GizaTheme
import mobi.giza.compose.ui.view.model.SearchViewModel
import mobi.giza.compose.ui.view.state.SearchUIState
import mobi.giza.compose.ui.theme.spacing
import mobi.giza.compose.resources.Res
import org.jetbrains.compose.resources.stringResource
import mobi.giza.compose.resources.profiles
import mobi.giza.compose.resources.recents
import mobi.giza.compose.resources.search
import mobi.giza.compose.resources.search_hashtags
import mobi.giza.compose.resources.trending_notes_functionality_coming_soon_in
import androidx.compose.material3.SnackbarHost
import mobi.giza.compose.ui.composable.widgets.LocalSnackbarHostState
import mobi.giza.compose.ui.theme.ConformancePreviews

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SearchScreen(
    activeUserPublicKey: String,
    initialSearchUIState: SearchUIState,
    nostrRepository: NostrRepository,
    searchRepository: SearchRepository,
    onNavigateToSearchResult: (Route) -> Unit,
    onNavigateToProfile: (Route) -> Unit
) {
    val searchViewModel: SearchViewModel = viewModel(
        factory = SearchViewModel.factory(
            initialSearchUIState = initialSearchUIState,
            nostrRepository = nostrRepository,
            searchRepository = searchRepository
        ),
    )
    val textFieldState = rememberTextFieldState()
    // Controls expansion state of the search bar
    var expanded by rememberSaveable { mutableStateOf(false) }

    // The SearchBar takes the window insets itself, so the scaffold gives its content none:
    // innerPadding is zero, and applied so that stays a decision rather than an oversight.
    Scaffold(
        snackbarHost = { SnackbarHost(LocalSnackbarHostState.current) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { isTraversalGroup = true }
            ) {

                SearchBar(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .semantics { traversalIndex = 0f },
                    inputField = {
                        SearchBarDefaults.InputField(
                            query = textFieldState.text.toString(),
                            onQueryChange = {
                                textFieldState.edit { replace(0, length, it) }
                                searchViewModel.filterLocalProfiles(it)
                            },
                            onSearch = {
                                if (textFieldState.text.isBlank()) {
                                    expanded = false
                                }

                            },
                            expanded = expanded,
                            onExpandedChange = { expanded = it },
                            placeholder = { Text(stringResource(Res.string.search)) },
                            leadingIcon = {
                                if (expanded) {
                                    IconButton(
                                        onClick = {
                                            expanded = false
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.ArrowBackIosNew,
                                            contentDescription = "Back"
                                        )
                                    }

                                } else {
                                    Icon(
                                        Icons.Default.Search,
                                        contentDescription = "Search"
                                    )
                                }
                            }
                        )
                    },
                    expanded = expanded,
                    onExpandedChange = { expanded = it },
                    windowInsets = TopAppBarDefaults.windowInsets
                ) {
                    if (textFieldState.text.isNotBlank()) {
                        // Display search results in a scrollable column
                        LazyColumn {
                            item {
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            textFieldState.text.toString()
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = stringResource(Res.string.search)
                                        )
                                    },
                                    leadingContent = {
                                        IconButton(
                                            onClick = {
                                                onNavigateToSearchResult.invoke(
                                                    SearchResultRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        textFieldState.text.toString()
                                                    )
                                                )
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.TravelExplore,
                                                contentDescription = "Search globally"
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clickable {
                                            onNavigateToSearchResult.invoke(
                                                SearchResultRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    textFieldState.text.toString()
                                                )
                                            )
                                        }
                                        .fillMaxWidth(),

                                )
                            }

                            item {
                                ListItem(
                                    headlineContent = { Text(textFieldState.text.toString()) },
                                    supportingContent = {
                                        Text(
                                            text = stringResource(Res.string.search_hashtags)
                                        )
                                    },
                                    leadingContent = {
                                        IconButton(
                                            onClick = {
                                                onNavigateToSearchResult.invoke(
                                                    SearchResultRoute(
                                                        activeUserPublicKey = activeUserPublicKey,
                                                        query = "#${
                                                            textFieldState.text.toString()
                                                                .replace("#", "")
                                                        }"
                                                    )
                                                )
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.Tag,
                                                contentDescription = "Search hashtags"
                                            )
                                        }
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clickable {
                                            onNavigateToSearchResult.invoke(
                                                SearchResultRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    "#${
                                                        textFieldState.text.toString()
                                                            .replaceFirst("#", "")
                                                    }"
                                                )
                                            )
                                        }
                                        .fillMaxWidth(),

                                    )
                            }
                            items(
                                items = searchViewModel.filteredProfiles
                            ) { profile ->
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = profile.humanReadableNameOrPubkey(),
                                            maxLines = 1,
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = profile.staticIdentifier() ?: "",
                                            color = ProfileColor.fromPublicKey(profile.publicKey),
                                            maxLines = 1,
                                        )
                                    },
                                    leadingContent = {
                                        ProfileAvatar(
                                            profile = profile,
                                            publicKey = profile.publicKey
                                        )
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clickable {
                                            onNavigateToProfile.invoke(
                                                NostrEventDetailRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    profile.nostrEventId
                                                )
                                            )
                                        }
                                        .fillMaxWidth(),

                                )
                            }
                        }
                    } else {
                        LazyColumn {
                            // Display search results in a scrollable column
                            item {
                                searchViewModel.searchableProfiles.let { searchableProfiles ->
                                    if (searchableProfiles.isNotEmpty()) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacing.space125),
                                            horizontalAlignment = Alignment.Start
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(MaterialTheme.spacing.space125),
                                            ) {
                                                Text(
                                                    text = stringResource(Res.string.profiles),
                                                    style = MaterialTheme.typography.titleMedium
                                                )
                                            }

                                            LazyRow {
                                                items(searchViewModel.searchableProfiles) { profile ->
                                                    Column(
                                                        modifier = Modifier.padding(MaterialTheme.spacing.space125).width(70.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.Center
                                                    ) {
                                                        IconButton(
                                                            modifier = Modifier
                                                                .size(IconButtonDefaults.mediumContainerSize()),
                                                            onClick = {
                                                                onNavigateToProfile.invoke(
                                                                    NostrEventDetailRoute(
                                                                        activeUserPublicKey = activeUserPublicKey,
                                                                        profile.nostrEventId
                                                                    )
                                                                )
                                                            }
                                                        ) {
                                                            ProfileAvatar(
                                                                size = 70.dp,
                                                                profile = profile,
                                                                publicKey = profile.publicKey
                                                            )
                                                        }

                                                        Text(
                                                            text = profile.humanReadableNameOrPubkey(),
                                                            color = ProfileColor.fromPublicKey(profile.publicKey),
                                                            overflow = TextOverflow.Ellipsis,
                                                            maxLines = 1,
                                                            style = MaterialTheme.typography.labelSmall
                                                        )
                                                    }

                                                }

                                            }

                                        }

                                    }
                                }
                            }
                            item {
                                if (searchViewModel.recentSearches.isNotEmpty()) {
                                    Column(
                                        modifier = Modifier.padding(MaterialTheme.spacing.space125),
                                    ) {
                                        Text(
                                            text = stringResource(Res.string.recents),
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    }
                                }
                            }
                            items(
                                items = searchViewModel.recentSearches,
                                key = { recentSearch -> recentSearch.query }
                            ) { recentSearch ->
                                ListItem(
                                    colors = ListItemDefaults.colors(
                                        containerColor = Color.Transparent
                                    ),
                                    headlineContent = { Text(recentSearch.query) },
                                    leadingContent = {
                                        Icon(
                                            Icons.Default.YoutubeSearchedFor,
                                            contentDescription = "Recent search"
                                        )
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clickable {
                                            onNavigateToSearchResult.invoke(
                                                SearchResultRoute(
                                                    activeUserPublicKey = activeUserPublicKey,
                                                    query = recentSearch.query
                                                )
                                            )
                                        }
                                        .fillMaxWidth(),
                                    trailingContent = {
                                        IconButton(
                                            onClick = {
                                                searchViewModel.removeRecentSearch(recentSearch)
                                            }
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "Remove search term"
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier.padding(MaterialTheme.spacing.space250).fillMaxWidth(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Doing this to have a way to know how much space the search bar is actually taking up.
                    TopAppBar(
                        title = {}
                    )
                    Text(
                        text = stringResource(Res.string.trending_notes_functionality_coming_soon_in),
                        style = MaterialTheme.typography.bodyLarge,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@ConformancePreviews
@Composable
private fun SearchScreenPreview() {
    GizaTheme {
        Surface(
            modifier = Modifier.padding(MaterialTheme.spacing.space250)
        ) {
            SearchScreen(
                activeUserPublicKey = "",
                initialSearchUIState = SearchUIState.Prompt,
                nostrRepository = NostrRepository.NO_OP_NOSTR_REPOSITORY,
                searchRepository = SearchRepository.NO_OP_SEARCH_REPOSITORY,
                onNavigateToSearchResult = {},
                onNavigateToProfile = {}
            )
        }
    }
}