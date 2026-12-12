package com.nari.ruilog.alarm.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** 通知渠道判定：webhook 是后台调度唯一实际外发的通道，规则里选中才推送。 */
class AlarmNotifierTest {

    @Test
    void webhookChannelIsRecognised() {
        assertThat(AlarmNotifier.wantsWebhook("webhook")).isTrue();
        assertThat(AlarmNotifier.wantsWebhook("sms,webhook")).isTrue();
        assertThat(AlarmNotifier.wantsWebhook("WEBHOOK")).isTrue();
        assertThat(AlarmNotifier.wantsWebhook("wecom")).isTrue();
    }

    @Test
    void otherChannelsDoNotTriggerWebhook() {
        assertThat(AlarmNotifier.wantsWebhook("sms")).isFalse();
        assertThat(AlarmNotifier.wantsWebhook("sms,email")).isFalse();
        assertThat(AlarmNotifier.wantsWebhook("")).isFalse();
        assertThat(AlarmNotifier.wantsWebhook(null)).isFalse();
    }
}
