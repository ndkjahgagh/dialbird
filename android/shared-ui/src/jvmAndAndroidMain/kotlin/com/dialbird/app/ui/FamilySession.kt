package com.dialbird.app.ui

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.dialbird.app.ui.theme.PlayBird

/** Unknown sessions never receive adult capabilities from a missing provider. */
val LocalAdultSession = staticCompositionLocalOf { false }

@Composable
fun FamilyMark(modifier: Modifier) = PlayBird(modifier)

val LocalReturnToFamily = staticCompositionLocalOf<(() -> Unit)?> { null }
