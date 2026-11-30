package com.documind.rag.trace;

import java.util.List;

/** 单条链路详情：运行记录 + 节点时间线。 */
public record RagTraceDetailVO(RagTraceRunVO run, List<RagTraceNodeVO> nodes) { }
