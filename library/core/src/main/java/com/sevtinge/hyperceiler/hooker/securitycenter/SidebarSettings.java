/*
  * This file is part of HyperCeiler.

  * HyperCeiler is free software: you can redistribute it and/or modify
  * it under the terms of the GNU Affero General Public License as
  * published by the Free Software Foundation, either version 3 of the
  * License.

  * This program is distributed in the hope that it will be useful,
  * but WITHOUT ANY WARRANTY; without even the implied warranty of
  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
  * GNU Affero General Public License for more details.

  * You should have received a copy of the GNU Affero General Public License
  * along with this program.  If not, see <https://www.gnu.org/licenses/>.

  * Copyright (C) 2023-2026 HyperCeiler Contributions
*/
package com.sevtinge.hyperceiler.hooker.securitycenter;

import androidx.preference.Preference;
import androidx.preference.PreferenceManager;

import com.sevtinge.hyperceiler.core.R;
import com.sevtinge.hyperceiler.dashboard.DashboardFragment;

public class SidebarSettings extends DashboardFragment {

    private static final String KEY_STYLE_MODE = "prefs_key_security_center_game_dock_blur_style_mode";
    private static final String KEY_TINT_COLOR = "prefs_key_security_center_game_dock_blur_tint_color";
    private static final String KEY_TINT_COLOR2 = "prefs_key_security_center_game_dock_blur_tint_color2";
    private static final String KEY_TINT_ALPHA = "prefs_key_security_center_game_dock_blur_tint_alpha";
    private static final String VALUE_CUSTOM = "custom";

    @Override
    public int getPreferenceScreenResId() {
        return R.xml.security_center_sidebar;
    }

    @Override
    public void initPrefs() {
        // 模糊样式：只有选中「自定义」时才显示两个色调与不透明度。
        //
        // 这里不能用 android:dependency 表达：它只判断依赖项是否「有值」，
        // 不判断值的具体内容，选「官方」时依然会把这三项显示出来。
        // 所以改由代码按实际值控制显隐。
        Preference styleMode = findPreference(KEY_STYLE_MODE);
        Preference tintColor = findPreference(KEY_TINT_COLOR);
        Preference tintColor2 = findPreference(KEY_TINT_COLOR2);
        Preference tintAlpha = findPreference(KEY_TINT_ALPHA);
        if (styleMode == null || tintColor == null || tintColor2 == null || tintAlpha == null) return;

        Preference[] tintPrefs = {tintColor, tintColor2, tintAlpha};
        applyTintVisibility(styleMode, tintPrefs);
        styleMode.setOnPreferenceChangeListener((preference, newValue) -> {
            // 回调在值写入之前触发，必须用 newValue 判断，不能读当前值
            setVisible(tintPrefs, VALUE_CUSTOM.equals(newValue));
            return true;
        });
    }

    private void applyTintVisibility(Preference styleMode, Preference[] tintPrefs) {
        setVisible(tintPrefs, VALUE_CUSTOM.equals(readStyleMode(styleMode)));
    }

    private void setVisible(Preference[] preferences, boolean visible) {
        for (Preference preference : preferences) {
            preference.setVisible(visible);
        }
    }

    /**
     * 读取当前模糊样式值。
     *
     * DropDownPreference 继承自 Preference（不是 ListPreference），
     * 因此没有 getValue()，只能从 SharedPreferences 读。
     */
    private String readStyleMode(Preference styleMode) {
        try {
            PreferenceManager manager = getPreferenceManager();
            if (manager == null) return VALUE_CUSTOM;
            return manager.getSharedPreferences()
                .getString(styleMode.getKey(), VALUE_CUSTOM);
        } catch (Throwable t) {
            return VALUE_CUSTOM;
        }
    }
}
