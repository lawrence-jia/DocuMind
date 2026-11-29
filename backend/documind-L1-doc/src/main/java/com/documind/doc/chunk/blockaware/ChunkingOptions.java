package com.documind.doc.chunk.blockaware;

import java.util.Map;

/** sealed interface（Java 17 引入）和普通 interface 的核心区别就一句话： 普通接口"谁都能实现"，sealed 接口"只允许列出来的那几个实现" */
public sealed interface ChunkingOptions
        permits FixedSizeOptions, TextBoundaryOptions, AdaptiveOptions {

    Map<String, Object> toConfigMap();
}
