package mobi.giza.compose.ui.composable.navigation

import androidx.navigation.NavDestinationBuilder
import androidx.navigation.compose.ComposeNavigator
import mobi.giza.compose.ui.composable.navigation.routes.GroupDmConversationRoute
import mobi.giza.compose.ui.composable.navigation.routes.ProposalListRoute
import mobi.giza.compose.ui.composable.navigation.routes.SelectQuorumRoute
import kotlin.test.Test

class RouteNavTypesIosTest {
    @Test
    fun routesWithCustomAndCollectionArgumentsBuildOnIos() {
        val navigator = ComposeNavigator()
        NavDestinationBuilder(navigator, ProposalListRoute::class, routeTypeMap).build()
        NavDestinationBuilder(navigator, SelectQuorumRoute::class, emptyMap()).build()
        NavDestinationBuilder(navigator, GroupDmConversationRoute::class, emptyMap()).build()
    }
}
