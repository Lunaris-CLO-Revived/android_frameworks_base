/*
 * Copyright (C) 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.statusbar.pipeline.mobile.ui.compose

import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement.spacedBy
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.sp
import com.android.systemui.Dependency
import com.android.systemui.lifecycle.rememberActivated
import com.android.systemui.res.R
import com.android.systemui.statusbar.featurepods.popups.ui.compose.dynamicIslandIconFade
import com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.MobileIconsState
import com.android.systemui.statusbar.pipeline.mobile.ui.viewmodel.StackedMobileIconViewModel
import com.android.systemui.statusbar.pipeline.shared.ui.composable.StackedMobileIcon
import com.android.systemui.tuner.TunerService

/** Renders the mobile icons for the status bar. */
@Composable
fun MobileIcons(
    state: MobileIconsState,
    stackedMobileIconViewModel: StackedMobileIconViewModel,
    modifier: Modifier = Modifier,
) {

    // TODO(414653733): The icon size should always be the same as the battery.
    val iconHeightDp = dimensionResource(R.dimen.status_bar_composable_icon_height_sp)

    val isStackable = state.isStackable
    if (isStackable) {
        StackedMobileIcon(
            viewModel = stackedMobileIconViewModel,
            modifier = modifier.height(iconHeightDp).dynamicIslandIconFade(),
        )
    } else {
        val showSmallNetworkType by produceState(initialValue = false) {
            val tunerService = Dependency.get(TunerService::class.java)
            val key = "system:" + Settings.System.STATUS_BAR_SMALL_NETWORK_TYPE
            val tunable = TunerService.Tunable { _, newValue ->
                value = TunerService.parseIntegerSwitch(newValue, false)
            }
            tunerService.addTunable(tunable, key)
            awaitDispose { tunerService.removeTunable(tunable) }
        }
        val mobileSubViewModels = state.mobileSubViewModels
        val iconPaddingSp = 4.sp
        val iconSpacingSp = 2.sp
        val padding = with(LocalDensity.current) { iconPaddingSp.toDp() }
        val spacing = with(LocalDensity.current) { iconSpacingSp.toDp() }

        Row(
            horizontalArrangement = spacedBy(spacing),
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier.height(iconHeightDp).padding(horizontal = padding),
        ) {
            mobileSubViewModels.forEach { mobileViewModel ->
                val id = mobileViewModel.subscriptionId
                key(id) {
                    MobileIcon(
                        state =
                            rememberActivated("MobileIconState[$id]") { mobileViewModel.create() },
                        showSmallNetworkType = showSmallNetworkType,
                    )
                }
            }
        }
    }
}
