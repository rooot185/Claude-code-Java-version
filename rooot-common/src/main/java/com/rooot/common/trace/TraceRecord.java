package com.rooot.common.trace;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/** 一条跨层追踪记录；runId 在首次收到运行命令时可以还不存在。 */
public record TraceRecord(String ts, String direction, String layer, String kind,
                          @JsonProperty("run_id") String runId, Integer step,
                          @JsonProperty("client_id") String clientId, Object data) {
    public static TraceRecord of(String direction, String layer, String kind,
                                 String runId, Integer step, String clientId, Object data) {
        return new TraceRecord(Instant.now().toString(), direction, layer, kind, runId, step, clientId, data);
    }
}
