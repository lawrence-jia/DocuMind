/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.documind.repository.graph;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图谱文档来源 {collectionName}_{docId} 的编解码。
 * docId 为雪花纯数字，右锚定末段 _数字，避免 kb 与 kb_hr 等前缀库名串库或误删。
 * parse 只解析单个来源；图谱多来源 file_path 应先按 LightRAG 的 <SEP> 分隔为独立 token。
 */
public record GraphFileSource(String collectionName, String docId) {

    private static final Pattern FORMAT = Pattern.compile("^(.+)_(\\d+)((?:\\.[A-Za-z0-9]+)*)$");

    public static String encode(String collectionName, String docId) {
        return collectionName + "_" + docId;
    }

    /** 跳过服务端目录前缀，容忍扩展名；不符合约定返回 null，绝不退化为子串匹配。 */
    public static GraphFileSource parse(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return null;
        }
        String baseName = filePath.substring(filePath.lastIndexOf('/') + 1);
        Matcher matcher = FORMAT.matcher(baseName);
        return matcher.matches() ? new GraphFileSource(matcher.group(1), matcher.group(2)) : null;
    }
}
