package com.dialbird.app

import androidx.annotation.StringRes

enum class NavSection(
    @StringRes val titleRes: Int,
    @StringRes val shortTitleRes: Int = titleRes,
) {
    HOME(R.string.nav_home),
    TV_GUIDE(R.string.nav_tv_guide, R.string.nav_guide_short),
    SPORTS(R.string.nav_events),
    FAVORITES(R.string.nav_favorites),
    ALL_CHANNELS(R.string.nav_all_channels, R.string.nav_channels_short),
    MULTI_VIEW(R.string.nav_multi_view),
    RECORDINGS(R.string.nav_recordings),
    VOD_LIBRARY(R.string.nav_on_demand, R.string.nav_on_demand_short),
    SETTINGS(R.string.nav_settings),
}

enum class SportsSubTab(
    @StringRes val labelRes: Int,
    @StringRes val shortLabelRes: Int = labelRes,
) {
    MY_TEAMS(R.string.nav_sports_my_teams),
    GAME_HUB(R.string.nav_sports_event_guide),
    REPLAYS(R.string.nav_sports_game_replays, R.string.nav_sports_replays_short),
}
