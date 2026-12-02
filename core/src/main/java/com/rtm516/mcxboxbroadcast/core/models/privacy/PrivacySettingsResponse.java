package com.rtm516.mcxboxbroadcast.core.models.privacy;

import java.util.List;

public record PrivacySettingsResponse(
    List<Setting> settings
) {
    public record Setting(String setting, String value) {
    }
}
