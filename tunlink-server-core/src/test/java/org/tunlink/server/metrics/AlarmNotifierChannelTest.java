/*
 * Copyright 2026 Tunlink Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.tunlink.server.metrics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AlarmNotifier 推送渠道识别与消息格式组包单测。
 */
class AlarmNotifierChannelTest {

    @Test
    @DisplayName("auto 渠道按 URL 特征识别飞书/钉钉/Telegram，其余走自定义")
    void resolveAuto() {
        assertThat(AlarmNotifier.resolveChannel("auto",
                "https://open.feishu.cn/open-apis/bot/v2/hook/xxx")).isEqualTo("feishu");
        assertThat(AlarmNotifier.resolveChannel("auto",
                "https://oapi.dingtalk.com/robot/send?access_token=xxx")).isEqualTo("dingtalk");
        assertThat(AlarmNotifier.resolveChannel("auto",
                "https://api.telegram.org/bot123:abc/sendMessage")).isEqualTo("telegram");
        assertThat(AlarmNotifier.resolveChannel("auto",
                "https://example.com/hook")).isEqualTo("custom");
        // 显式配置优先于 URL 特征
        assertThat(AlarmNotifier.resolveChannel("feishu",
                "https://oapi.dingtalk.com/robot/send")).isEqualTo("feishu");
    }

    @Test
    @DisplayName("飞书格式：msg_type=text + content.text 摘要")
    void feishuBody() {
        String body = AlarmNotifier.buildBody("feishu", "", 1L, "error",
                "tunnel", "client1", "客户端离线");
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertThat(json.get("msg_type").getAsString()).isEqualTo("text");
        assertThat(json.getAsJsonObject("content").get("text").getAsString())
                .contains("[Tunlink error]").contains("客户端离线").contains("client1");
    }

    @Test
    @DisplayName("钉钉格式：msgtype=text + text.content 摘要")
    void dingtalkBody() {
        String body = AlarmNotifier.buildBody("dingtalk", "", 1L, "warn",
                "security", "", "白名单拒绝");
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertThat(json.get("msgtype").getAsString()).isEqualTo("text");
        assertThat(json.getAsJsonObject("text").get("content").getAsString())
                .contains("[Tunlink warn]").contains("白名单拒绝")
                .doesNotContain("（客户端"); // clientKey 为空不追加
    }

    @Test
    @DisplayName("Telegram 格式：chat_id 取自 URL 查询参数")
    void telegramBody() {
        String url = "https://api.telegram.org/bot123:abc/sendMessage?chat_id=987654";
        String body = AlarmNotifier.buildBody("telegram", url, 1L, "error",
                "tunnel", "", "客户端离线");
        JsonObject json = JsonParser.parseString(body).getAsJsonObject();
        assertThat(json.get("chat_id").getAsString()).isEqualTo("987654");
        assertThat(json.get("text").getAsString()).contains("[Tunlink error]");
        assertThat(AlarmNotifier.extractTelegramChatId(url)).isEqualTo("987654");
        assertThat(AlarmNotifier.extractTelegramChatId("https://api.telegram.org/bot1:a/sendMessage"))
                .isEmpty();
    }

    @Test
    @DisplayName("自定义格式：原生告警 JSON 字段齐全")
    void customBody() {
        String body = AlarmNotifier.buildBody("custom", "", 1718160000000L, "warn",
                "tunnel", "client2", "端口绑定失败");
        assertThat(body)
                .contains("\"time\":")
                .contains("\"level\":\"warn\"")
                .contains("\"type\":\"tunnel\"")
                .contains("\"clientKey\":\"client2\"")
                .contains("\"message\":\"端口绑定失败\"");
    }
}
