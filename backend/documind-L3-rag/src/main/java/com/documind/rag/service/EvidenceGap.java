package com.documind.rag.service;

import com.documind.rag.prompt.EvidenceSnapshot;
import com.documind.rag.retrieval.RagEvidence;

import java.util.Locale;

/** A refusal is a candidate for verification only. It can never authorize general generation. */
public final class EvidenceGap {
    private EvidenceGap() {}

    public static boolean strongHit(EvidenceSnapshot snapshot) {
        return snapshot.passages().stream().anyMatch(p -> {
            if (!(p.source() instanceof RagEvidence.Vector vector)) return true;
            // Hit.score is the retriever's raw rank (e.g. unbounded BM25), not reranker confidence.
            Double distance = vector.hit().distance();
            return distance != null && distance <= .35;
        });
    }

    /** Conservative detector for pure abstention/no-evidence drafts (bilingual ZH/EN). */
    public static boolean looksLikeAbstention(String answer) {
        if (answer == null || answer.isBlank()) return true;
        String trimmed = answer.strip();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        // Check leading summary/verdict sentence first: an explicit abstention header like
        // "无法确定所问城市——本轮证据不含关于 X 的信息" is an abstention even if it cites irrelevant
        // passages below to document what was checked.
        String lead = lower.length() > 220 ? lower.substring(0, 220) : lower;
        boolean leadExplicitRefusal = lead.contains("无法确定")
                || lead.contains("无法回答")
                || lead.contains("无法确认")
                || lead.contains("无法给出")
                || lead.contains("无法判断")
                || lead.contains("无法完成")
                || lead.contains("无法从知识库")
                || lead.contains("无法据库内资料")
                || lead.contains("不含任何关于")
                || lead.contains("不包含关于")
                || lead.contains("知识库不包含")
                || lead.contains("知识库中不包含")
                || lead.contains("知识库未包含")
                || lead.contains("知识库暂无足够依据")
                || lead.contains("知识库中未找到")
                || lead.contains("知识库中没有")
                || lead.contains("知识库没有")
                || lead.contains("知识库中缺少")
                || lead.contains("知识库中缺乏")
                || lead.contains("知识库缺乏")
                || lead.contains("库内没有")
                || lead.contains("未找到相关")
                || lead.contains("没有找到相关")
                || lead.contains("无相关记录")
                || lead.contains("缺少回答该问题")
                || lead.contains("资料中未提及")
                || lead.contains("现有资料未提供")
                || lead.contains("现有资料中未找到")
                || lead.contains("未在知识库中找到")
                || lead.contains("insufficient information")
                || lead.contains("insufficient evidence")
                || lead.contains("not enough information")
                || lead.contains("does not contain")
                || lead.contains("do not contain")
                || lead.contains("found no ")
                || lead.contains("did not find")
                || lead.contains("didn't find")
                || lead.contains("could not find")
                || lead.contains("couldn't find")
                || lead.contains("no document")
                || lead.contains("no record")
                || lead.contains("no evidence")
                || lead.contains("no relevant evidence")
                || lead.contains("no information in the provided")
                || lead.contains("not mentioned in the provided")
                || lead.contains("cannot be determined")
                || lead.contains("cannot be answered")
                || lead.contains("cannot answer")
                || lead.contains("could not answer")
                || lead.contains("unable to determine")
                || lead.contains("unable to find")
                || lead.contains("cannot give a verified answer");
        return leadExplicitRefusal;
    }

}
