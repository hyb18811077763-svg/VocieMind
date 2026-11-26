package com.xiaomi.eagle.test.official;

import com.xiaomi.eagle.official.projection.OfficialNotifyPort;

import java.util.ArrayList;
import java.util.List;

/** 记录型生产端：断言"发了几条、内容是什么"，并可模拟 broker 故障。 */
public class RecordingNotifyPort implements OfficialNotifyPort {

    public record Sent(String key, String body, String msgId) {
    }

    public final List<Sent> sent = new ArrayList<>();
    public boolean fail;
    public boolean available = true;

    @Override
    public boolean available() {
        return available;
    }

    @Override
    public String send(String key, String body) throws Exception {
        if (fail) {
            throw new IllegalStateException("模拟 broker 不可用");
        }
        String msgId = "msg-" + (sent.size() + 1);
        sent.add(new Sent(key, body, msgId));
        return msgId;
    }
}
